package core

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// SocketProtector is implemented on the Kotlin side by the VpnService. Every
// outbound socket created by the engine (resolver UDP sockets, DoT/DoH TLS
// sockets, diagnostics) is passed through it so that tunnel traffic never
// loops back into the TUN device.
type SocketProtector interface {
	Protect(fd int32) bool
}

// MappedDNSResolver bridges hev's synthetic IPv4 pool to its live hostname
// table. Implementations must return only the hostname mapped to the exact IP.
type MappedDNSResolver interface {
	LookupMappedDNS(ip string) string
}

// Engine is the gomobile-bound root object.
type Engine struct {
	mu      sync.Mutex
	cfg     Config
	running bool
	ctx     context.Context
	cancel  context.CancelFunc
	clones    map[string]*clone
	order     []string
	socks     *socksServer
	udpgw     *udpgwManager
	resolvers *resolverPool

	startedAt time.Time
	rr        atomic.Uint64
	logs      *logRing

	wrrMu        sync.Mutex // guards clone.wrrCredit
	balMu        sync.Mutex // guards lastDecision
	lastDecision BalancerSnapshot

	protectorMu sync.RWMutex
	protector   SocketProtector

	mappedDNSMu       sync.Mutex
	mappedDNSRecords  map[string]mappedDNSRecord
	mappedDNSMisses   atomic.Int64
	mappedDNSLastErr  string
	mappedDNSResolver MappedDNSResolver
}

// NewEngine parses and validates the JSON configuration and returns an idle
// engine. Call Start to bind the SOCKS balancer and bring up clones.
func NewEngine(configJSON string) (*Engine, error) {
	cfg, err := parseConfig(configJSON)
	if err != nil {
		return nil, err
	}
	e := &Engine{
		cfg:              cfg,
		clones:           map[string]*clone{},
		mappedDNSRecords: make(map[string]mappedDNSRecord),
		resolvers:        newResolverPool(nil),
		logs:             newLogRing(900, cfg.LogLevel),
	}
	e.resolvers.eng = e
	e.resolvers.syncConfig(cfg)
	e.logs.infof("engine", "engine initialised with %d clone(s), strategy=%s", len(cfg.Clones), cfg.Strategy)
	return e, nil
}

// SetProtector installs the VpnService socket protector. It may be called
// before or after Start.
func (e *Engine) SetProtector(p SocketProtector) {
	e.protectorMu.Lock()
	e.protector = p
	e.protectorMu.Unlock()
}

// SetMappedDNSResolver installs the native mapped-DNS lookup bridge.
func (e *Engine) SetMappedDNSResolver(resolver MappedDNSResolver) {
	e.mappedDNSMu.Lock()
	e.mappedDNSResolver = resolver
	e.mappedDNSMu.Unlock()
}

func (e *Engine) control(network, address string, c syscall.RawConn) error {
	e.protectorMu.RLock()
	p := e.protector
	e.protectorMu.RUnlock()
	if p == nil {
		return nil
	}
	if err := c.Control(func(fd uintptr) {
		// The app is also excluded from the VPN, so a false return is not
		// fatal; it only means the kernel already bypasses the tunnel.
		_ = p.Protect(int32(fd))
	}); err != nil {
		return fmt.Errorf("protect raw conn: %w", err)
	}
	return nil
}

// Start binds the local SOCKS5 balancer and starts every enabled clone.
func (e *Engine) Start() error {
	e.mu.Lock()
	if e.running {
		e.mu.Unlock()
		return nil
	}
	cfg := e.cfg
	if len(cfg.Clones) == 0 {
		e.mu.Unlock()
		return errors.New("no clones configured: add a profile and spawn at least one clone")
	}

	ctx, cancel := context.WithCancel(context.Background())
	e.ctx = ctx
	e.cancel = cancel
	e.clones = make(map[string]*clone, len(cfg.Clones))
	e.order = e.order[:0]
	for _, cc := range cfg.Clones {
		c := newClone(e, ctx, cc)
		e.clones[cc.ID] = c
		e.order = append(e.order, cc.ID)
	}
	e.udpgw = newUDPGWManager(e)
	e.resolvers.syncConfig(cfg)
	e.logs.setLevel(cfg.LogLevel)
	e.mu.Unlock()

	socks, err := newSocksServer(e)
	if err != nil {
		cancel()
		e.mu.Lock()
		e.ctx, e.cancel = nil, nil
		e.clones, e.order, e.udpgw = nil, nil, nil
		e.mu.Unlock()
		e.logs.errorf("engine", "cannot bind socks balancer: %v", err)
		return fmt.Errorf("bind socks5 balancer: %w", err)
	}

	e.mu.Lock()
	e.socks = socks
	e.running = true
	e.startedAt = time.Now()
	udpgw := e.udpgw
	e.mu.Unlock()

	socks.start(ctx)
	udpgw.start(ctx)
	e.resolvers.startProbeLoop(ctx)

	for _, id := range cfg.Clones {
		e.mu.Lock()
		c := e.clones[id.ID]
		e.mu.Unlock()
		if c != nil {
			c.start()
		}
	}

	e.logs.infof("engine", "engine started: socks5://%s:%d, %d clone(s)", cfg.SocksHost, cfg.SocksPort, len(cfg.Clones))
	return nil
}

// Stop tears the whole engine down. Per-clone resources are closed
// independently so a stuck clone cannot prevent the others from stopping.
func (e *Engine) Stop() error {
	e.mu.Lock()
	if !e.running {
		e.mu.Unlock()
		return nil
	}
	cancel := e.cancel
	socks := e.socks
	udpgw := e.udpgw
	clones := e.clones
	ctx := e.ctx

	e.running = false
	e.cancel = nil
	e.ctx = nil
	e.clones = nil
	e.order = nil
	e.socks = nil
	e.udpgw = nil
	e.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if socks != nil {
		socks.close()
	}
	if udpgw != nil {
		udpgw.close()
	}
	var wg sync.WaitGroup
	for _, c := range clones {
		wg.Add(1)
		go func(c *clone) {
			defer wg.Done()
			c.stop()
		}(c)
	}
	wg.Wait()
	if ctx != nil {
		select {
		case <-ctx.Done():
		case <-time.After(2 * time.Second):
		}
	}
	e.logs.infof("engine", "engine stopped")
	return nil
}

// Close implements the lifecycle expected by Kotlin.
func (e *Engine) Close() error { return e.Stop() }

// IsRunning reports whether the engine is currently started.
func (e *Engine) IsRunning() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.running
}

// ReconcileReport describes the non-destructive diff applied by UpdateConfig.
type ReconcileReport struct {
	Running      bool   `json:"running"`
	Started      int    `json:"started"`
	Restarted    int    `json:"restarted"`
	Kept         int    `json:"kept"`
	Removed      int    `json:"removed"`
	SocksRebound bool   `json:"socksRebound"`
	Message      string `json:"message"`
}

// UpdateConfig applies a new configuration. While running, clones whose
// per-clone fingerprint changed are restarted; a change to global transport
// tuning (buffers, cipher, timeouts, polling) recycles every clone because
// those values are only read when a session is built. New clones are started
// independently and removed clones tear down only their own resources.
func (e *Engine) UpdateConfig(configJSON string) (string, error) {
	cfg, err := parseConfig(configJSON)
	if err != nil {
		return "", err
	}

	e.mu.Lock()
	oldCfg := e.cfg
	if !e.running {
		e.cfg = cfg
		e.resolvers.syncConfig(cfg)
		e.logs.setLevel(cfg.LogLevel)
		e.mu.Unlock()
		e.logs.infof("engine", "configuration stored (%d clones); engine idle", len(cfg.Clones))
		return mustJSON(ReconcileReport{Running: false, Message: "configuration stored"}), nil
	}

	ctx := e.ctx
	old := e.clones
	newMap := make(map[string]*clone, len(cfg.Clones))
	var toStop []*clone
	var toStart []*clone
	report := ReconcileReport{Running: true}
	transportChanged := oldCfg.transportFingerprint() != cfg.transportFingerprint()
	if transportChanged {
		e.logs.infof("engine", "transport tuning changed; recycling all clones")
	}
	socksPortChanged := oldCfg.SocksHost != cfg.SocksHost ||
		oldCfg.SocksPort != cfg.SocksPort ||
		oldCfg.HevSocksPort != cfg.HevSocksPort
	shareChanged := oldCfg.Share.Enabled != cfg.Share.Enabled ||
		(cfg.Share.Enabled && oldCfg.shareFingerprint() != cfg.shareFingerprint())
	if shareChanged && !socksPortChanged {
		e.logs.infof("engine", "hotshare settings changed; rebinding SOCKS5 listener")
	}

	for _, cc := range cfg.Clones {
		if existing, ok := old[cc.ID]; ok {
			if !transportChanged && existing.fingerprint == fingerprintClone(cc) {
				newMap[cc.ID] = existing
				report.Kept++
				continue
			}
			toStop = append(toStop, existing)
			fresh := newClone(e, ctx, cc)
			newMap[cc.ID] = fresh
			toStart = append(toStart, fresh)
			report.Restarted++
			continue
		}
		fresh := newClone(e, ctx, cc)
		newMap[cc.ID] = fresh
		toStart = append(toStart, fresh)
		report.Started++
	}
	for id, existing := range old {
		if _, keep := newMap[id]; !keep {
			toStop = append(toStop, existing)
			report.Removed++
		}
	}

	e.cfg = cfg
	e.clones = newMap
	e.order = e.order[:0]
	for _, cc := range cfg.Clones {
		e.order = append(e.order, cc.ID)
	}
	e.resolvers.syncConfig(cfg)
	e.logs.setLevel(cfg.LogLevel)
	e.mu.Unlock()

	var stopWG sync.WaitGroup
	for _, c := range toStop {
		stopWG.Add(1)
		go func(c *clone) {
			defer stopWG.Done()
			e.logs.infof("engine", "reconcile: stopping clone %s", c.cfg.Name)
			c.stop()
		}(c)
	}
	stopWG.Wait()
	for _, c := range toStart {
		c.start()
	}

	if socksPortChanged {
		e.logs.warnf("engine", "SOCKS address/port change applies on the next connection; active sessions keep the old listener")
	} else if shareChanged {
		report.SocksRebound = e.rebindSocks(oldCfg)
	}
	if oldCfg.UdpGwEnabled != cfg.UdpGwEnabled || oldCfg.UdpGwPort != cfg.UdpGwPort || oldCfg.UdpGwRemote != cfg.UdpGwRemote {
		e.rebindUDPGW()
	}

	report.Message = fmt.Sprintf("applied: %d kept, %d restarted, %d started, %d removed",
		report.Kept, report.Restarted, report.Started, report.Removed)
	e.logs.infof("engine", "reconcile: %s", report.Message)
	return mustJSON(report), nil
}

func (e *Engine) rebindSocks(previous Config) bool {
	e.mu.Lock()
	old := e.socks
	e.socks = nil
	ctx := e.ctx
	running := e.running
	e.mu.Unlock()
	if old != nil {
		old.close()
	}
	if !running || ctx == nil {
		return old != nil
	}
	fresh, err := newSocksServer(e)
	if err != nil {
		e.logs.errorf("engine", "socks rebind failed: %v", err)
		// Best effort: restore the previous binding so the tunnel is not left
		// without a SOCKS listener after a rejected configuration.
		restore, restoreErr := newSocksServerWithConfig(e, previous)
		if restoreErr == nil {
			e.mu.Lock()
			if e.running && e.ctx == ctx {
				e.socks = restore
			}
			e.mu.Unlock()
			restore.start(ctx)
			e.logs.warnf("engine", "previous socks listener restored after rebind failure")
		} else {
			e.logs.errorf("engine", "could not restore previous socks listener: %v", restoreErr)
		}
		return false
	}
	e.mu.Lock()
	if e.running && e.ctx == ctx {
		e.socks = fresh
	}
	e.mu.Unlock()
	fresh.start(ctx)
	cfg := e.config()
	e.logs.infof("engine", "socks listener rebound on %s (share=%t auth=%s)",
		fresh.publicAddr, cfg.Share.Enabled, cfg.Share.Auth.Mode)
	return true
}

func (e *Engine) rebindUDPGW() {
	e.mu.Lock()
	old := e.udpgw
	ctx := e.ctx
	e.udpgw = newUDPGWManager(e)
	fresh := e.udpgw
	e.mu.Unlock()
	if old != nil {
		old.close()
	}
	if ctx != nil {
		fresh.start(ctx)
	}
	e.logs.infof("engine", "udpgw bridge reconfigured")
}

// onResolverProbed wakes clones that are waiting to connect when a fallback
// resolver recovers, and logs a non-disruptive diagnostic when an active
// tunnel uses a resolver whose background probe failed. Resolver probe
// failures never tear down or reconnect an active healthy/degraded tunnel.
func (e *Engine) onResolverProbed(res ResolverConfig, ok bool) {
	if e == nil {
		return
	}
	key := resolverKey(res)
	for _, c := range e.cloneList() {
		if !clonePoolContains(c.cfg.Resolvers, key) {
			continue
		}
		c.mu.RLock()
		sess := c.sess
		state := c.state
		c.mu.RUnlock()
		if sess != nil {
			if !ok && sess.resolverKey == key && (state == StateHealthy || state == StateDegraded) {
				c.logEvent("debug", "resolver_probe_failed_tunnel_operational",
					"resolver=%s state=%s action=none", res.Name, string(state))
			}
			continue
		}
		if ok && state != StateDisabled && state != StateStopped &&
			e.resolvers != nil && e.resolvers.allowNudge(c.cfg.ID, 45*time.Second) {
			c.requestReconnect("resolver_recovered", false)
		}
	}
}

func clonePoolContains(pool []ResolverConfig, key string) bool {
	for _, r := range pool {
		if resolverKey(r) == key {
			return true
		}
	}
	return false
}

// NotifyNetworkChange is called from the Android ConnectivityManager callback.
// Clones reconnect promptly instead of waiting for backoff timers. Repeated
// callbacks are coalesced by each clone's reconnect gate so one network change
// produces at most one reconnect cycle.
func (e *Engine) NotifyNetworkChange() {
	cfg := e.config()
	if !cfg.AutoReconnect {
		e.logs.infof("engine", "network_change_ignored reason=auto_reconnect_disabled")
		return
	}
	e.mu.Lock()
	clones := e.cloneSliceLocked()
	e.mu.Unlock()
	nudged := 0
	for _, c := range clones {
		if c.reconnectOnNetworkChange() {
			nudged++
		}
	}
	e.logs.infof("engine", "event=network_change nudged=%d clones=%d auto_reconnect=true", nudged, len(clones))
}

// ReconnectAll asks every active clone to rebuild its transport without
// touching the Android VpnService or recreating the TUN device. The request is
// coalesced per clone, so a concurrent manual reconnect and network callback
// cannot start overlapping reconnect cycles.
func (e *Engine) ReconnectAll() {
	e.mu.Lock()
	clones := e.cloneSliceLocked()
	running := e.running
	e.mu.Unlock()
	if !running {
		return
	}
	n := 0
	for _, c := range clones {
		if c.requestReconnectForce("manual_reconnect") {
			n++
		}
	}
	e.logs.infof("engine", "event=manual_reconnect_requested clones=%d", n)
}

// ResetStats zeroes every traffic counter without touching active sessions.
func (e *Engine) ResetStats() {
	e.mu.Lock()
	clones := e.cloneSliceLocked()
	udpgw := e.udpgw
	e.mu.Unlock()
	now := time.Now()
	for _, c := range clones {
		c.resetStats(now)
	}
	if udpgw != nil {
		udpgw.resetStats()
	}
	e.resetMappedDNSDiagnostics()
	e.logs.infof("engine", "traffic counters reset")
}

// DrainLogs returns and clears the pending log buffer as a JSON array.
func (e *Engine) DrainLogs() string {
	return mustJSON(e.logs.drain())
}

// Snapshot returns the full telemetry document as JSON.
func (e *Engine) Snapshot() string {
	e.mu.Lock()
	running := e.running
	startedAt := e.startedAt
	cfg := e.cfg
	clones := e.cloneSliceLocked()
	udpgw := e.udpgw
	socks := e.socks
	resolvers := e.resolvers
	e.mu.Unlock()

	socksAddr := net.JoinHostPort(cfg.SocksHost, strconv.Itoa(cfg.SocksPort))
	if socks != nil && socks.publicAddr != "" {
		socksAddr = socks.publicAddr
	}
	snap := Snapshot{
		Running:     running,
		Version:     Version(),
		Strategy:    cfg.Strategy,
		SocksAddr:   socksAddr,
		StartedAtMs: startedAtMs(running, startedAt),
		Clones:      make([]CloneSnapshot, 0, len(clones)),
		Share: ShareSnapshot{
			Enabled:     cfg.Share.Enabled,
			Bind:        cfg.Share.Bind,
			Port:        cfg.Share.SocksPort,
			HTTPEnabled: cfg.Share.HTTPEnabled,
			AuthMode:    cfg.Share.Auth.Mode,
		},
	}
	snap.MappedDnsMetadataMisses, snap.MappedDnsLastError = e.mappedDNSDiagnostics()
	if socks != nil {
		snap.Share.Active = socks.shareActive
		snap.Share.Address = socks.publicAddr
		snap.Share.LastError = socks.bindErr
	}
	if resolvers != nil {
		snap.Resolvers = resolvers.snapshot()
	}
	if snap.Resolvers == nil {
		snap.Resolvers = []ResolverSnapshot{}
	}
	now := time.Now()
	for _, c := range clones {
		cs := c.snapshot(now)
		if udpgw != nil {
			cs.UdpGwHealth, cs.UdpGwLastError, cs.UdpGwVerifiedAtMs = udpgw.cloneHealthSnapshot(c.cfg.ID)
		}
		snap.Clones = append(snap.Clones, cs)
		snap.Total++
		if cs.Enabled {
			snap.Active++
		}
		if cs.State == string(StateHealthy) {
			snap.Healthy++
		}
		snap.TotalTxBytes += cs.TxBytes
		snap.TotalRxBytes += cs.RxBytes
		snap.TxBps += cs.TxBps
		snap.RxBps += cs.RxBps
		snap.ActiveConns += cs.ActiveConns
		snap.TotalConns += cs.TotalConns
	}
	if udpgw != nil {
		snap.UdpGw = udpgw.snapshot()
	}
	snap.Balancer = e.balancerSnapshot(cfg)
	return mustJSON(snap)
}

func (e *Engine) cloneSliceLocked() []*clone {
	out := make([]*clone, 0, len(e.order))
	for _, id := range e.order {
		if c, ok := e.clones[id]; ok && c != nil {
			out = append(out, c)
		}
	}
	return out
}

func (e *Engine) cloneList() []*clone {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.cloneSliceLocked()
}

func (e *Engine) cloneByID(id string) *clone {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.clones[id]
}

func (e *Engine) config() Config {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.cfg
}

// RecoverClone wakes a quarantined/backing-off clone immediately and resets
// its consecutive failure counters. Other clones are untouched.
func (e *Engine) RecoverClone(id string) bool {
	e.mu.Lock()
	c := e.clones[id]
	running := e.running
	e.mu.Unlock()
	if !running || c == nil || !c.cfg.Enabled {
		return false
	}
	c.recoverNow()
	return true
}

func (e *Engine) pickResolver(c *clone, attempt uint64, ctx context.Context) *ResolverConfig {
	if e.resolvers == nil {
		return c.cfg.resolverFor(attempt)
	}
	if attempt == 0 && e.config().QuickProbeOnConnect {
		return e.resolvers.quickChoose(ctx, e, c)
	}
	return e.resolvers.choose(c.cfg, c.cfg.ID)
}

// dialViaAny implements pre-stream failover: up to three distinct healthy
// clones are tried before the SOCKS client is told the request failed.
func (e *Engine) dialViaAny(ctx context.Context, addr string) (net.Conn, *clone, error) {
	tried := map[string]bool{}
	var lastErr error
	for attempt := 0; attempt < 3; attempt++ {
		c := e.pickClone(tried)
		if c == nil {
			break
		}
		tried[c.cfg.ID] = true
		conn, err := c.dial(ctx, addr)
		if err == nil {
			e.logs.debugf("socks", "connected %s via clone %s", addr, c.cfg.Name)
			return conn, c, nil
		}
		lastErr = err
		if isNonTransportDialError(err) {
			e.logs.debugf("socks", "clone %s could not reach %s: %v (trying next)", c.cfg.Name, addr, err)
		} else {
			c.noteFailure(err)
			e.logs.warnf("socks", "clone %s failed dial %s: %v (trying next)", c.cfg.Name, addr, c.safeErrText(err))
		}
	}
	if lastErr == nil {
		lastErr = errors.New("no healthy clone available")
	}
	return nil, nil, lastErr
}

func (e *Engine) deliverUDP(src *net.UDPAddr, payload []byte, client *net.UDPAddr) {
	e.mu.Lock()
	s := e.socks
	e.mu.Unlock()
	if s != nil {
		s.deliverUDP(src, payload, client)
	}
}

func (e *Engine) udpgwCloneDown(id string) {
	e.mu.Lock()
	m := e.udpgw
	e.mu.Unlock()
	if m != nil {
		m.onCloneDown(id)
	}
}

func (e *Engine) udpgwCloneDegraded(id string) {
	e.mu.Lock()
	m := e.udpgw
	e.mu.Unlock()
	if m != nil {
		m.onCloneDegraded(id)
	}
}

// udpResolver returns a *net.Resolver whose upstream sockets are protected.
func (e *Engine) udpResolver() *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			d := &net.Dialer{Timeout: 6 * time.Second, Control: e.control}
			return d.DialContext(ctx, network, address)
		},
	}
}

func lookupHost(ctx context.Context, r *net.Resolver, host string) ([]net.IP, error) {
	host = strings.TrimSpace(host)
	if ip := net.ParseIP(host); ip != nil {
		return []net.IP{ip}, nil
	}
	addrs, err := r.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	out := make([]net.IP, 0, len(addrs))
	for _, a := range addrs {
		out = append(out, a.IP)
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("no addresses for %s", host)
	}
	return out, nil
}

func startedAtMs(running bool, t time.Time) int64 {
	if !running || t.IsZero() {
		return 0
	}
	return t.UnixMilli()
}
