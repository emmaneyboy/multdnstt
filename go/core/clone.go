package core

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	dnstt "github.com/net2share/vaydns/client"
	"golang.org/x/crypto/ssh"
)

// HealthState is the isolated health of a single clone. One clone can be
// quarantined while every other clone keeps serving traffic.
type HealthState string

const (
	StateDisabled     HealthState = "disabled"
	StateConnecting   HealthState = "connecting"
	StateHealthy      HealthState = "healthy"
	StateDegraded     HealthState = "degraded"
	StateReconnecting HealthState = "reconnecting"
	StateQuarantined  HealthState = "quarantined"
	StateStopped      HealthState = "stopped"
)

const (
	quarantineAfter    = 5
	quarantineDuration = 60 * time.Second
	healthInterval     = 20 * time.Second
	dialTimeout        = 20 * time.Second
)

var (
	errNotConnected = errors.New("clone transport not connected")
	errDialTimeout  = errors.New("direct-tcpip dial timeout")
)

type cloneSession struct {
	ssh      *ssh.Client
	tunnel   *dnstt.Tunnel
	stream   net.Conn
	resolver string
}

type dialResult struct {
	conn net.Conn
	err  error
}

// clone is one isolated dnstt + SSH transport.
type clone struct {
	engine      *Engine
	parent      context.Context
	cfg         CloneConfig
	fingerprint string

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup

	mu           sync.RWMutex
	state        HealthState
	lastErr      string
	resolver     string
	latencyMs    int64
	failures     int
	softFailures int
	startedAt    time.Time
	sess         *cloneSession

	txBytes     atomic.Int64
	rxBytes     atomic.Int64
	activeConns atomic.Int64
	totalConns  atomic.Int64
	attempt     atomic.Uint64

	rateMu     sync.Mutex
	txBps      float64
	rxBps      float64
	lastTx     int64
	lastRx     int64
	lastSample time.Time

	notify chan struct{}
}

func newClone(e *Engine, parent context.Context, cfg CloneConfig) *clone {
	initial := StateReconnecting
	if !cfg.Enabled {
		initial = StateDisabled
	}
	return &clone{
		engine:      e,
		parent:      parent,
		cfg:         cfg,
		fingerprint: fingerprintClone(cfg),
		state:       initial,
		notify:      make(chan struct{}, 1),
	}
}

func (c *clone) start() {
	if c.parent == nil || c.parent.Err() != nil {
		return
	}
	if !c.cfg.Enabled {
		c.setState(StateDisabled, "")
		return
	}
	c.ctx, c.cancel = context.WithCancel(c.parent)
	c.wg.Add(1)
	go c.supervise()
}

func (c *clone) stop() {
	if c.cancel != nil {
		c.cancel()
	}
	c.closeSession()
	done := make(chan struct{})
	go func() {
		c.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(8 * time.Second):
	}
	c.setState(StateStopped, "")
}

func (c *clone) logf(level, format string, args ...any) {
	c.engine.logs.add(level, scopeFor(c.cfg.Name), fmt.Sprintf(format, args...))
}

// supervise is the fault-isolation boundary of one clone.
func (c *clone) supervise() {
	defer c.wg.Done()
	backoff := time.Second

	for {
		if c.ctx.Err() != nil {
			c.setState(StateStopped, "")
			return
		}
		if !c.cfg.Enabled {
			c.setState(StateDisabled, "")
			if !c.sleep(10 * time.Second) {
				return
			}
			continue
		}

		c.setState(StateConnecting, "")
		c.logf("info", "bringing up dnstt + ssh transport")
		sess, err := c.connect(c.ctx)
		if err != nil {
			if c.ctx.Err() != nil {
				c.setState(StateStopped, "")
				return
			}
			failures := c.fail(err)
			c.logf("warn", "connect failed (%d/%d): %v", failures, quarantineAfter, err)
			if failures >= quarantineAfter {
				c.setState(StateQuarantined, err.Error())
				c.logf("warn", "clone quarantined for %s; other clones keep serving traffic", quarantineDuration)
				if !c.sleep(quarantineDuration) {
					return
				}
				backoff = time.Second
				continue
			}
			c.setState(StateReconnecting, err.Error())
			if !c.sleep(backoff) {
				return
			}
			backoff *= 2
			if backoff > 30*time.Second {
				backoff = 30 * time.Second
			}
			continue
		}

		backoff = time.Second
		c.installSession(sess)
		c.setState(StateHealthy, "")
		c.drainNotify()

		probeCtx, cancel := context.WithTimeout(c.ctx, 12*time.Second)
		probeErr := c.probe(probeCtx)
		cancel()
		if probeErr != nil {
			c.logf("warn", "initial keep-alive probe failed: %v", probeErr)
		} else {
			c.logf("info", "healthy via resolver %s (rtt %dms)", sess.resolver, c.latency())
		}

		c.runHealthy()
		c.closeSession()
		if c.ctx.Err() != nil {
			c.setState(StateStopped, "")
			return
		}
		c.setState(StateReconnecting, c.lastError())
		c.logf("warn", "session dropped, reconnecting")
		if !c.sleep(500 * time.Millisecond) {
			return
		}
	}
}

func (c *clone) runHealthy() {
	ticker := time.NewTicker(healthInterval)
	defer ticker.Stop()
	probeFailures := 0

	for {
		select {
		case <-c.ctx.Done():
			return
		case <-c.notify:
			c.logf("info", "reconnect requested by engine")
			return
		case <-ticker.C:
			ctx, cancel := context.WithTimeout(c.ctx, 12*time.Second)
			err := c.probe(ctx)
			cancel()
			if err != nil {
				probeFailures++
				c.setErr(err)
				c.logf("warn", "keep-alive probe failed (%d/2): %v", probeFailures, err)
				if probeFailures >= 2 {
					c.setState(StateReconnecting, err.Error())
					return
				}
				c.setState(StateDegraded, err.Error())
				continue
			}
			probeFailures = 0
			if c.stateNow() == StateDegraded {
				c.setState(StateHealthy, "")
				c.logf("info", "clone recovered")
			}
		}
	}
}

func (c *clone) connect(ctx context.Context) (*cloneSession, error) {
	cfg := c.engine.config()
	if strings.TrimSpace(c.cfg.Domain) == "" {
		return nil, errors.New("profile has no dnstt domain")
	}
	if strings.TrimSpace(c.cfg.PublicKey) == "" {
		return nil, errors.New("profile has no dnstt public key")
	}
	// Zero-based attempt: the first connection uses the clone's preferred
	// resolver (Resolvers[0]); reconnects rotate through the fallbacks.
	resolver := c.cfg.resolverFor(c.attempt.Add(1) - 1)
	if resolver == nil {
		return nil, errors.New("no enabled resolvers assigned to this clone")
	}

	r, err := dnstt.NewResolver(dnstt.ResolverType(resolver.Type), resolver.Address)
	if err != nil {
		return nil, fmt.Errorf("resolver %q: %w", resolver.Name, err)
	}
	r.DialerControl = c.engine.control
	r.UDPWorkers = 4
	r.UDPTimeout = 1500 * time.Millisecond
	r.UDPSharedSocket = true
	r.UDPAcceptErrors = false

	ts, err := dnstt.NewTunnelServer(c.cfg.Domain, c.cfg.PublicKey)
	if err != nil {
		return nil, fmt.Errorf("dnstt server: %w", err)
	}
	ts.DnsttCompat = cfg.DNSTTCompat
	if cfg.RecordType != "" {
		ts.RecordType = cfg.RecordType
	}
	if cfg.MaxQnameLen > 0 {
		ts.MaxQnameLen = cfg.MaxQnameLen
	}
	if cfg.MaxNumLabels > 0 {
		ts.MaxNumLabels = cfg.MaxNumLabels
	}

	t, err := dnstt.NewTunnel(r, ts)
	if err != nil {
		return nil, fmt.Errorf("create tunnel: %w", err)
	}
	t.HandshakeTimeout = 25 * time.Second
	t.OpenStreamTimeout = 20 * time.Second
	t.KeepAlive = time.Duration(cfg.KeepAliveSeconds) * time.Second
	if t.KeepAlive < 5*time.Second {
		t.KeepAlive = 5 * time.Second
	}
	if cfg.DNSTTCompat {
		t.IdleTimeout = 2 * time.Minute
	} else {
		t.IdleTimeout = 90 * time.Second
	}
	t.PacketQueueSize = 512

	stream, err := c.setupTunnel(ctx, t, ts)
	if err != nil {
		_ = t.Close()
		return nil, err
	}

	sshClient, err := c.handshakeSSH(ctx, stream)
	if err != nil {
		_ = stream.Close()
		_ = t.Close()
		return nil, fmt.Errorf("ssh handshake: %w", err)
	}

	return &cloneSession{ssh: sshClient, tunnel: t, stream: stream, resolver: resolver.Address}, nil
}

func (c *clone) setupTunnel(ctx context.Context, t *dnstt.Tunnel, ts dnstt.TunnelServer) (net.Conn, error) {
	steps := []struct {
		name string
		fn   func() error
	}{
		{"resolver connection", t.InitiateResolverConnection},
		{"dns packet conn", func() error { return t.InitiateDNSPacketConn(ts.Addr) }},
		{"kcp", func() error { return t.InitiateKCPConn(ts.MTU) }},
		{"noise handshake", t.InitiateNoiseChannel},
		{"smux session", t.InitiateSmuxSession},
	}
	deadline := time.Now().Add(90 * time.Second)
	for _, step := range steps {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			return nil, errors.New("tunnel setup deadline exceeded")
		}
		done := make(chan error, 1)
		go func(fn func() error) { done <- fn() }(step.fn)
		select {
		case err := <-done:
			if err != nil {
				return nil, fmt.Errorf("%s: %w", step.name, err)
			}
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(remaining):
			return nil, fmt.Errorf("%s timed out", step.name)
		}
	}

	streamCh := make(chan dialResult, 1)
	go func() {
		conn, err := t.OpenStream()
		streamCh <- dialResult{conn: conn, err: err}
	}()
	select {
	case r := <-streamCh:
		if r.err != nil {
			return nil, fmt.Errorf("open stream: %w", r.err)
		}
		return r.conn, nil
	case <-ctx.Done():
		_ = t.Close()
		return nil, ctx.Err()
	case <-time.After(30 * time.Second):
		return nil, errors.New("open stream timed out")
	}
}

func (c *clone) handshakeSSH(ctx context.Context, stream net.Conn) (*ssh.Client, error) {
	auths := make([]ssh.AuthMethod, 0, 2)
	if key := strings.TrimSpace(c.cfg.SSHPrivateKey); key != "" {
		signer, err := ssh.ParsePrivateKey([]byte(key))
		if err != nil {
			c.logf("warn", "ssh private key could not be parsed: %v", err)
		} else {
			auths = append(auths, ssh.PublicKeys(signer))
		}
	}
	if c.cfg.SSHPassword != "" || len(auths) == 0 {
		auths = append(auths, ssh.Password(c.cfg.SSHPassword))
	}

	sshCfg := &ssh.ClientConfig{
		User: c.cfg.SSHUser,
		Auth: auths,
		// dnstt endpoints are usually self-hosted and the tunnel is already
		// authenticated by the Noise public key, so host key pinning is
		// intentionally relaxed here. Pin keys in production deployments.
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
	}

	_ = stream.SetDeadline(time.Now().Add(30 * time.Second))
	type result struct {
		client *ssh.Client
		err    error
	}
	ch := make(chan result, 1)
	go func() {
		conn, chans, reqs, err := ssh.NewClientConn(stream, c.cfg.effectiveSSHAddr(), sshCfg)
		if err != nil {
			ch <- result{nil, err}
			return
		}
		ch <- result{ssh.NewClient(conn, chans, reqs), nil}
	}()

	select {
	case <-ctx.Done():
		_ = stream.Close()
		return nil, ctx.Err()
	case <-time.After(35 * time.Second):
		_ = stream.Close()
		return nil, errors.New("ssh handshake timed out")
	case r := <-ch:
		if r.err != nil {
			return nil, r.err
		}
		_ = stream.SetDeadline(time.Time{})
		return r.client, nil
	}
}

func (c *clone) installSession(sess *cloneSession) {
	c.mu.Lock()
	c.sess = sess
	c.resolver = sess.resolver
	c.lastErr = ""
	c.startedAt = time.Now()
	c.mu.Unlock()
}

func (c *clone) closeSession() {
	c.mu.Lock()
	sess := c.sess
	c.sess = nil
	c.mu.Unlock()
	if sess == nil {
		return
	}
	if sess.ssh != nil {
		_ = sess.ssh.Close()
	}
	if sess.tunnel != nil {
		_ = sess.tunnel.Close()
	}
	if sess.stream != nil {
		_ = sess.stream.Close()
	}
	c.engine.udpgwCloneDown(c.cfg.ID)
}

func (c *clone) probe(ctx context.Context) error {
	target := c.cfg.effectiveKeepAlive(c.engine.config().KeepAliveTarget)
	start := time.Now()
	conn, err := c.dialRaw(ctx, target)
	if err != nil {
		return err
	}
	_ = conn.Close()
	latency := time.Since(start)
	c.mu.Lock()
	c.latencyMs = latency.Milliseconds()
	c.mu.Unlock()
	return nil
}

func (c *clone) dialRaw(ctx context.Context, addr string) (net.Conn, error) {
	c.mu.RLock()
	sess := c.sess
	c.mu.RUnlock()
	if sess == nil || sess.ssh == nil {
		return nil, errNotConnected
	}
	ch := make(chan dialResult, 1)
	go func() {
		conn, err := sess.ssh.Dial("tcp", addr)
		ch <- dialResult{conn: conn, err: err}
	}()
	select {
	case r := <-ch:
		if r.err != nil {
			return nil, r.err
		}
		return r.conn, nil
	case <-ctx.Done():
		go drainDial(ch)
		return nil, ctx.Err()
	case <-time.After(dialTimeout):
		go drainDial(ch)
		return nil, errDialTimeout
	}
}

func drainDial(ch <-chan dialResult) {
	if r, ok := <-ch; ok && r.conn != nil {
		_ = r.conn.Close()
	}
}

// dial opens a counted, pooled direct-tcpip channel through this clone.
func (c *clone) dial(ctx context.Context, addr string) (net.Conn, error) {
	conn, err := c.dialRaw(ctx, addr)
	if err != nil {
		return nil, err
	}
	c.activeConns.Add(1)
	c.totalConns.Add(1)
	return &countingConn{Conn: conn, c: c}, nil
}

func (c *clone) setState(state HealthState, errText string) {
	c.mu.Lock()
	c.state = state
	if errText != "" {
		c.lastErr = errText
	}
	if state == StateHealthy {
		c.failures = 0
		c.softFailures = 0
	}
	c.mu.Unlock()
}

func (c *clone) setErr(err error) {
	if err == nil {
		return
	}
	c.mu.Lock()
	c.lastErr = err.Error()
	c.mu.Unlock()
}

func (c *clone) fail(err error) int {
	c.mu.Lock()
	c.failures++
	c.lastErr = err.Error()
	n := c.failures
	c.mu.Unlock()
	return n
}

// noteFailure is the soft-failure path used when an established stream dies.
// Three soft failures within the probe window force a transport recycle.
func (c *clone) noteFailure(err error) {
	if err == nil {
		return
	}
	c.mu.Lock()
	c.softFailures++
	c.lastErr = err.Error()
	n := c.softFailures
	c.mu.Unlock()
	if n >= 3 {
		c.triggerReconnect()
	}
}

func (c *clone) triggerReconnect() {
	select {
	case c.notify <- struct{}{}:
	default:
	}
}

func (c *clone) reconnectOnNetworkChange() bool {
	c.mu.RLock()
	reconnect := c.sess != nil && (c.state == StateHealthy || c.state == StateDegraded)
	c.mu.RUnlock()
	if !reconnect {
		return false
	}
	c.triggerReconnect()
	return true
}

func (c *clone) drainNotify() {
	select {
	case <-c.notify:
	default:
	}
}

func (c *clone) stateNow() HealthState {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.state
}

func (c *clone) lastError() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.lastErr
}

func (c *clone) latency() int64 {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.latencyMs
}

func (c *clone) latencyScore() int64 {
	c.mu.RLock()
	l := c.latencyMs
	c.mu.RUnlock()
	if l <= 0 {
		return 500 + c.activeLoad()*25
	}
	return l + c.activeLoad()*10
}

func (c *clone) activeLoad() int64 {
	return c.activeConns.Load()
}

func (c *clone) priority() int {
	return c.cfg.Priority
}

func (c *clone) weight() int {
	return c.cfg.Weight
}

func (c *clone) usable(exclude map[string]bool) bool {
	if exclude != nil && exclude[c.cfg.ID] {
		return false
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.cfg.Enabled && c.state == StateHealthy && c.sess != nil
}

func (c *clone) degradedUsable(exclude map[string]bool) bool {
	if exclude != nil && exclude[c.cfg.ID] {
		return false
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.cfg.Enabled && c.state == StateDegraded && c.sess != nil
}

func (c *clone) snapshot(now time.Time) CloneSnapshot {
	c.mu.RLock()
	state := c.state
	lastErr := c.lastErr
	resolver := c.resolver
	latency := c.latencyMs
	failures := c.failures
	started := c.startedAt
	c.mu.RUnlock()

	tx, rx := c.txBytes.Load(), c.rxBytes.Load()
	c.rateMu.Lock()
	if c.lastSample.IsZero() {
		c.lastSample = now
		c.lastTx, c.lastRx = tx, rx
	} else if dt := now.Sub(c.lastSample).Seconds(); dt > 0.05 {
		c.txBps = float64(tx-c.lastTx) / dt
		c.rxBps = float64(rx-c.lastRx) / dt
		c.lastTx, c.lastRx, c.lastSample = tx, rx, now
	}
	if c.txBps < 0 {
		c.txBps = 0
	}
	if c.rxBps < 0 {
		c.rxBps = 0
	}
	txBps, rxBps := c.txBps, c.rxBps
	c.rateMu.Unlock()

	uptime := int64(0)
	if state == StateHealthy && !started.IsZero() {
		uptime = now.Sub(started).Milliseconds()
	}

	return CloneSnapshot{
		ID:          c.cfg.ID,
		Name:        c.cfg.Name,
		ProfileID:   c.cfg.ProfileID,
		Domain:      c.cfg.Domain,
		State:       string(state),
		Enabled:     c.cfg.Enabled,
		Priority:    c.cfg.Priority,
		Weight:      c.cfg.Weight,
		Resolver:    resolver,
		LatencyMs:   latency,
		TxBytes:     tx,
		RxBytes:     rx,
		TxBps:       txBps,
		RxBps:       rxBps,
		ActiveConns: c.activeConns.Load(),
		TotalConns:  c.totalConns.Load(),
		Failures:    failures,
		LastError:   lastErr,
		UptimeMs:    uptime,
	}
}

func (c *clone) resetStats(now time.Time) {
	c.txBytes.Store(0)
	c.rxBytes.Store(0)
	c.totalConns.Store(0)
	c.rateMu.Lock()
	c.txBps, c.rxBps = 0, 0
	c.lastTx, c.lastRx = 0, 0
	c.lastSample = now
	c.rateMu.Unlock()
}

func (c *clone) sleep(d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-c.ctx.Done():
		return false
	case <-c.notify:
		return true
	case <-timer.C:
		return true
	}
}

// countingConn attributes bytes to the clone that carries them and keeps the
// active connection gauge accurate.
type countingConn struct {
	net.Conn
	c         *clone
	closeOnce sync.Once
}

func (cc *countingConn) Read(p []byte) (int, error) {
	n, err := cc.Conn.Read(p)
	if n > 0 {
		cc.c.rxBytes.Add(int64(n))
	}
	return n, err
}

func (cc *countingConn) Write(p []byte) (int, error) {
	n, err := cc.Conn.Write(p)
	if n > 0 {
		cc.c.txBytes.Add(int64(n))
	}
	return n, err
}

func (cc *countingConn) Close() error {
	err := cc.Conn.Close()
	cc.closeOnce.Do(func() {
		cc.c.activeConns.Add(-1)
	})
	return err
}

func (cc *countingConn) CloseWrite() error {
	if cw, ok := cc.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}
