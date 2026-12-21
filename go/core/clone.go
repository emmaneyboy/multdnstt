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

	dnsttclient "github.com/emmaneyboy/multdnstt/core/dnsttclient"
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
	quarantineDuration = 30 * time.Second
	minProbeInterval   = 10 * time.Second
	dialTimeout        = 20 * time.Second
	sshHandshakeGrace  = 5 * time.Second
	probeTimeout       = 15 * time.Second
	degradeAfter       = 2 // consecutive transport probe failures before showing Degraded
	recycleAfter       = 3 // consecutive failures before recycling the whole transport
)

var (
	errNotConnected = errors.New("clone transport not connected")
	errDialTimeout  = errors.New("direct-tcpip dial timeout")
)

type cloneSession struct {
	ssh         *ssh.Client
	tunnel      *dnsttclient.Tunnel
	stream      net.Conn
	resolver    string
	resolverKey string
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
	latencyAt    time.Time // when latencyMs was last measured
	failures     int
	softFailures int
	startedAt    time.Time

	// Balancer bookkeeping (see balancer.go).
	recoveredAt     time.Time // last transition into StateHealthy
	failPressure    float64   // time-decayed failure score
	failPressureAt  time.Time
	pressureDecayAt time.Time
	wrrCredit       int64 // smooth WRR credit; guarded by Engine.wrrMu
	sess         *cloneSession

	txBytes     atomic.Int64
	rxBytes     atomic.Int64
	activeConns atomic.Int64
	opening     atomic.Int64 // channels currently being dialled
	totalConns  atomic.Int64
	attempt     atomic.Uint64
	lastSuccess atomic.Int64 // UnixNano of the last successful direct-tcpip dial

	rateMu     sync.Mutex
	txBps      float64
	rxBps      float64
	lastTx     int64
	lastRx     int64
	lastSample time.Time
	peakBps    float64   // best observed tx+rx rate, decays with capacityHalfLife
	peakAt     time.Time // when peakBps was last updated

	compressionNotice sync.Once
	notify            chan struct{}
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

func (c *clone) connectTimeout() time.Duration {
	seconds := c.engine.config().ConnectTimeoutSec
	if seconds <= 0 {
		return dialTimeout
	}
	return time.Duration(seconds) * time.Second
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
		connectCtx, cancel := context.WithTimeout(c.ctx, c.connectTimeout())
		sess, err := c.connect(connectCtx)
		cancel()
		if err != nil {
			if c.ctx.Err() != nil {
				c.setState(StateStopped, "")
				return
			}
			failures := c.fail(err)
			limit := c.engine.config().MaxReconnect
			c.logf("warn", "connect failed (%d%s): %v", failures, reconnectLimitLabel(limit), err)
			if limit > 0 && failures >= limit {
				c.setState(StateQuarantined, err.Error())
				c.logf("warn", "clone quarantined for %s after %d failed attempts; other clones keep serving traffic", quarantineDuration, failures)
				c.resetFailures()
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

		probeCtx, cancel := context.WithTimeout(c.ctx, probeTimeout)
		probeErr := c.probe(probeCtx)
		cancel()
		if probeErr != nil {
			if isTargetChannelError(probeErr) {
				c.logf("debug", "keep-alive target unreachable, transport is healthy: %v", probeErr)
			} else {
				c.logf("warn", "initial keep-alive probe failed: %v", probeErr)
			}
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
	interval := time.Duration(c.engine.config().KeepAliveSeconds) * time.Second
	if interval < minProbeInterval {
		interval = minProbeInterval
	}
	ticker := time.NewTicker(interval)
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
			ctx, cancel := context.WithTimeout(c.ctx, probeTimeout)
			err := c.probe(ctx)
			cancel()
			if err != nil {
				// A rejected direct-tcpip channel means sshd answered but the
				// target/ACL could not be reached. The DNS tunnel and SSH
				// transport are still alive, so this must not degrade the clone.
				if isTargetChannelError(err) {
					c.logf("debug", "keep-alive target unreachable, transport remains healthy: %v", err)
					probeFailures = 0
					if c.stateNow() == StateDegraded {
						c.setState(StateHealthy, "")
						c.logf("info", "clone recovered (ssh transport reachable)")
					}
					continue
				}
				recentWindow := interval * 2
				if recentWindow > 30*time.Second {
					recentWindow = 30 * time.Second
				}
				if c.recentSuccess(recentWindow) {
					// Real proxied traffic opened a channel recently, so this
					// probe timeout is congestion rather than a dead transport.
					c.logf("debug", "keep-alive probe timed out but traffic succeeded recently; keeping healthy: %v", err)
					probeFailures = 0
					if c.stateNow() == StateDegraded {
						c.setState(StateHealthy, "")
						c.logf("info", "clone recovered (recent proxied traffic)")
					}
					continue
				}
				probeFailures++
				c.setErr(err)
				if key := c.currentResolverKey(); key != "" && c.engine != nil && c.engine.resolvers != nil {
					c.engine.resolvers.recordSoftFailure(key, err)
				}
				c.logf("warn", "keep-alive probe failed (%d/%d): %v", probeFailures, recycleAfter, err)
				if probeFailures >= recycleAfter {
					c.setState(StateReconnecting, err.Error())
					return
				}
				// Keep a clone in rotation for one transient miss. Only mark it
				// degraded after a second consecutive transport failure.
				if probeFailures >= degradeAfter {
					c.setState(StateDegraded, err.Error())
				}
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
	// Zero-based attempt: the first connection uses the resolver pool's
	// scored/spread choice (with optional quick probe-on-connect); reconnects
	// immediately rotate away from failed or cooling-down resolvers.
	attempt := c.attempt.Add(1) - 1
	resolver := c.engine.pickResolver(c, attempt, ctx)
	if resolver == nil {
		return nil, errors.New("no enabled resolvers assigned to this clone")
	}
	resolverKeyValue := resolverKey(*resolver)

	logf := func(level, format string, args ...any) {
		c.logf(level, "dnstt: "+format, args...)
	}
	if cfg.Compression {
		c.compressionNotice.Do(func() {
			c.logf("warn", "compression is enabled in settings but the dnstt/SSH transport negotiates no stream compression; continuing uncompressed")
		})
	}
	dialStart := time.Now()
	tunnel, err := dnsttclient.Dial(ctx, dnsttclient.Options{
		Domain:       c.cfg.Domain,
		PublicKey:    c.cfg.PublicKey,
		ResolverType: resolver.Type,
		ResolverAddr: resolver.Address,
		UTLS:         cfg.UTLS,
		Control:      c.engine.control,
		// The app package is excluded from the VPN, so host-name resolution
		// may use the Android system resolver. The resolver sockets and the
		// DoH/DoT TCP sockets are still protected by Control.
		Resolver:           nil,
		Logf:               logf,
		SendBufferBytes:    cfg.sendBufferBytes(),
		RecvBufferBytes:    cfg.recvBufferBytes(),
		TCPNoDelay:         cfg.TCPNoDelay,
		KCPNoDelay:         cfg.KCPNoDelay,
		ConnectTimeout:     c.connectTimeout(),
		DNSPollInterval:    time.Duration(cfg.DNSPollIntervalMs) * time.Millisecond,
		DNSMaxPollInterval: time.Duration(cfg.DNSMaxPollIntervalMs) * time.Millisecond,
	})
	if err != nil {
		if c.engine.resolvers != nil {
			c.engine.resolvers.recordFailure(resolverKeyValue, err, isTimeoutError(err, ctx))
		}
		return nil, fmt.Errorf("dnstt %s via %q: %w", resolver.Type, resolver.Name, err)
	}
	if c.engine.resolvers != nil {
		c.engine.resolvers.recordSuccess(resolverKeyValue, time.Since(dialStart))
	}

	stream, err := tunnel.OpenStream()
	if err != nil {
		if c.engine.resolvers != nil {
			c.engine.resolvers.recordSoftFailure(resolverKeyValue, err)
		}
		_ = tunnel.Close()
		return nil, fmt.Errorf("open dnstt stream: %w", err)
	}

	sshClient, err := c.handshakeSSH(ctx, stream)
	if err != nil {
		_ = stream.Close()
		_ = tunnel.Close()
		return nil, fmt.Errorf("ssh handshake: %w", err)
	}

	return &cloneSession{
		ssh:         sshClient,
		tunnel:      tunnel,
		stream:      stream,
		resolver:    resolver.Address,
		resolverKey: resolverKeyValue,
	}, nil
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
	if ciphers := sshCipherPreference(c.engine.config().Cipher); len(ciphers) > 0 {
		sshCfg.Ciphers = ciphers
	}

	timeout := c.connectTimeout()
	_ = stream.SetDeadline(time.Now().Add(timeout))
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
	case <-time.After(timeout + sshHandshakeGrace):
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
	if c.engine != nil && c.engine.resolvers != nil && sess.resolverKey != "" {
		c.engine.resolvers.setActive(sess.resolverKey, 1)
	}
}

func (c *clone) closeSession() {
	c.mu.Lock()
	sess := c.sess
	c.sess = nil
	c.mu.Unlock()
	if sess == nil {
		return
	}
	if c.engine != nil && c.engine.resolvers != nil && sess.resolverKey != "" {
		c.engine.resolvers.setActive(sess.resolverKey, -1)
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
	c.latencyAt = time.Now()
	c.lastErr = ""
	c.mu.Unlock()
	c.noteSuccess()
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
	case <-time.After(c.connectTimeout()):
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
	// A slow dial already counts as load so the balancer does not oversubscribe
	// a clone while its channels are still opening.
	c.opening.Add(1)
	conn, err := c.dialRaw(ctx, addr)
	if err != nil {
		c.opening.Add(-1)
		return nil, err
	}
	c.markTraffic()
	c.activeConns.Add(1)
	c.totalConns.Add(1)
	c.opening.Add(-1)
	return &countingConn{Conn: conn, c: c}, nil
}

// markTraffic records a real proxied channel. Health probes do not call this,
// so an idle clone still detects a genuinely dead transport quickly.
func (c *clone) markTraffic() {
	c.lastSuccess.Store(time.Now().UnixNano())
	c.noteSuccess()
}

// recentSuccess reports whether a real SOCKS direct-tcpip channel was opened
// recently. A channel open proves the DNS + SSH transport is alive even if a
// keep-alive probe times out.
func (c *clone) recentSuccess(window time.Duration) bool {
	last := c.lastSuccess.Load()
	if last <= 0 {
		return false
	}
	return time.Since(time.Unix(0, last)) <= window
}

func (c *clone) setState(state HealthState, errText string) {
	c.mu.Lock()
	previous := c.state
	c.state = state
	if state == StateHealthy && previous != StateHealthy {
		c.recoveredAt = time.Now()
	}
	if errText != "" {
		c.lastErr = errText
	}
	if state == StateHealthy {
		c.failures = 0
		c.softFailures = 0
	}
	c.mu.Unlock()
	if c.engine != nil && (state == StateDegraded || state == StateReconnecting || state == StateQuarantined || state == StateStopped) {
		c.engine.udpgwCloneDegraded(c.cfg.ID)
	}
}

// currentResolverKey returns the pool key of the active session's resolver.
func (c *clone) currentResolverKey() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	if c.sess == nil {
		return ""
	}
	return c.sess.resolverKey
}

// recoverNow is the one-tap recovery path for a clone: reset consecutive
// failures and wake any backoff/quarantine sleep immediately.
func (c *clone) recoverNow() {
	c.mu.Lock()
	c.failures = 0
	c.softFailures = 0
	c.lastErr = ""
	if c.state == StateQuarantined {
		c.state = StateReconnecting
	}
	c.mu.Unlock()
	c.triggerReconnect()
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
	halfLife := c.tuning().failHalfLife
	c.mu.Lock()
	c.addPressureLocked(1.0, time.Now(), halfLife)
	c.failures++
	c.lastErr = err.Error()
	n := c.failures
	c.mu.Unlock()
	return n
}

// isTargetChannelError reports whether sshd rejected a direct-tcpip request
// (unreachable target, ACL, channel limit). In that case the tunnel and SSH
// transport are demonstrably alive, so it must not count towards clone health.
func isTargetChannelError(err error) bool {
	var oce *ssh.OpenChannelError
	return errors.As(err, &oce)
}

// isNonTransportDialError filters out failures caused by the destination or by
// a caller timeout. Counting those as clone failures made busy/unreachable
// websites recycle healthy DNS transports.
func isNonTransportDialError(err error) bool {
	if isTargetChannelError(err) {
		return true
	}
	return errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded)
}

// noteFailure is the soft-failure path used when an established stream dies.
// Three soft failures within the probe window force a transport recycle.
func (c *clone) noteFailure(err error) {
	if err == nil {
		return
	}
	halfLife := c.tuning().failHalfLife
	c.mu.Lock()
	c.addPressureLocked(0.5, time.Now(), halfLife)
	c.softFailures++
	c.lastErr = err.Error()
	n := c.softFailures
	c.mu.Unlock()
	if n >= 3 {
		c.triggerReconnect()
	}
}

// noteSuccess decays soft failures whenever a real channel opens, so errors
// spread over hours do not accumulate into a spurious transport recycle.
func (c *clone) noteSuccess() {
	c.mu.Lock()
	c.softFailures = 0
	c.decayPressureOnSuccessLocked(time.Now())
	c.mu.Unlock()
}

func (c *clone) resetFailures() {
	c.mu.Lock()
	c.failures = 0
	c.softFailures = 0
	c.mu.Unlock()
}

func reconnectLimitLabel(limit int) string {
	if limit <= 0 {
		return ""
	}
	return fmt.Sprintf("/%d", limit)
}

func sshCipherPreference(cipher string) []string {
	var preferred string
	switch cipher {
	case "chacha20-poly1305":
		preferred = ssh.CipherChaCha20Poly1305
	case "aes128-gcm":
		preferred = ssh.CipherAES128GCM
	case "aes256-gcm":
		preferred = ssh.CipherAES256GCM
	case "aes128-ctr":
		preferred = ssh.CipherAES128CTR
	case "aes192-ctr":
		preferred = ssh.CipherAES192CTR
	case "aes256-ctr":
		preferred = ssh.CipherAES256CTR
	default:
		return nil
	}
	supported := ssh.SupportedAlgorithms().Ciphers
	out := make([]string, 0, len(supported)+1)
	out = append(out, preferred)
	for _, candidate := range supported {
		if candidate != preferred {
			out = append(out, candidate)
		}
	}
	return out
}

// adaptiveScore blends measured latency, active load, recent failures,
// priority/weight and short-term throughput. Lower is better. An unmeasured
// clone is treated as a mid-latency candidate so it is probed without being
// preferred over a known healthy clone.
func (c *clone) adaptiveScore() int64 {
	return c.adaptiveScoreWith(c.tuning())
}

// adaptiveScoreWith scores the clone with an explicit tuning profile so the
// balancer resolves the profile once per pick instead of once per clone.
func (c *clone) adaptiveScoreWith(t balancerTuning) int64 {
	now := time.Now()
	c.mu.RLock()
	latency := c.latencyMs
	latencyAt := c.latencyAt
	state := c.state
	recovered := c.recoveredAt
	priority := c.cfg.Priority
	weight := c.cfg.Weight
	c.mu.RUnlock()

	if weight < 1 {
		weight = 1
	}
	score := effectiveLatency(latency, latencyAt, now)
	score += float64(c.activeLoad()) * t.loadPenalty
	score += c.failurePressureAt(now, t.failHalfLife) * t.failurePenalty
	score += float64(priority) * 40.0
	if state == StateDegraded {
		score += t.degradedPenalty
	}
	if !recovered.IsZero() {
		if age := now.Sub(recovered); age >= 0 && age < rampDuration {
			score += (1 - float64(age)/float64(rampDuration)) * t.rampPenalty
		}
	}
	if t.capacityAware {
		peak, current := c.capacityBps(now)
		score += capacityAdjustment(peak, current)
	} else if tp := c.throughputBps(); tp > 0 {
		bonus := tp / 1024.0 * 40.0
		if bonus > 1200.0 {
			bonus = 1200.0
		}
		score -= bonus
	}
	if c.recentSuccess(30 * time.Second) {
		score -= 150.0
	}
	if score < 10.0 {
		score = 10.0
	}
	score = score * 10.0 / float64(weight)
	return int64(score)
}

func (c *clone) throughputBps() float64 {
	c.rateMu.Lock()
	defer c.rateMu.Unlock()
	return c.txBps + c.rxBps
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
	at := c.latencyAt
	degraded := c.state == StateDegraded
	c.mu.RUnlock()
	var score int64
	if l <= 0 {
		score = unmeasuredLatency + c.activeLoad()*25
	} else {
		score = int64(effectiveLatency(l, at, time.Now())) + c.activeLoad()*10
	}
	if degraded {
		score += degradedLatencyPenalty
	}
	return score
}

// activeLoad is established connections plus channels still being opened.
func (c *clone) activeLoad() int64 {
	return c.activeConns.Load() + c.opening.Load()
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
	softFailures := c.softFailures
	started := c.startedAt
	c.mu.RUnlock()

	resolverState := ""
	var resolverScore int64
	if c.engine != nil && c.engine.resolvers != nil && resolver != "" {
		for _, r := range c.cfg.Resolvers {
			if r.Address == resolver {
				resolverState, resolverScore = c.engine.resolvers.health(r)
				break
			}
		}
	}
	failureStreak := failures
	if failureStreak == 0 {
		failureStreak = softFailures
	}
	score := c.adaptiveScore() / 10

	tx, rx := c.txBytes.Load(), c.rxBytes.Load()
	txBps, rxBps := c.sampleRates(now, 50*time.Millisecond)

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
		ActiveConns:   c.activeConns.Load(),
		TotalConns:    c.totalConns.Load(),
		Failures:      failures,
		FailureStreak: failureStreak,
		SoftFailures:  softFailures,
		Score:         score,
		ResolverState: resolverState,
		ResolverScore: resolverScore,
		LastError:     lastErr,
		UptimeMs:      uptime,
	}
}

// sampleRates refreshes the tx/rx rates when more than minInterval has passed
// since the previous sample, tracks the peak-throughput estimate, and returns
// the current rates. Both the stats snapshot and the balancer call it, so the
// rates stay fresh even when nothing is polling the UI.
func (c *clone) sampleRates(now time.Time, minInterval time.Duration) (txBps, rxBps float64) {
	tx, rx := c.txBytes.Load(), c.rxBytes.Load()
	c.rateMu.Lock()
	defer c.rateMu.Unlock()
	if c.lastSample.IsZero() {
		c.lastSample = now
		c.lastTx, c.lastRx = tx, rx
	} else if dt := now.Sub(c.lastSample); dt > minInterval {
		secs := dt.Seconds()
		c.txBps = float64(tx-c.lastTx) / secs
		c.rxBps = float64(rx-c.lastRx) / secs
		c.lastTx, c.lastRx, c.lastSample = tx, rx, now
		if c.txBps < 0 {
			c.txBps = 0
		}
		if c.rxBps < 0 {
			c.rxBps = 0
		}
		cur := c.txBps + c.rxBps
		if !c.peakAt.IsZero() {
			c.peakBps *= decayFactor(now.Sub(c.peakAt), capacityHalfLife)
		}
		if cur > c.peakBps {
			c.peakBps = cur
		}
		c.peakAt = now
	}
	if c.txBps < 0 {
		c.txBps = 0
	}
	if c.rxBps < 0 {
		c.rxBps = 0
	}
	return c.txBps, c.rxBps
}

// capacityBps returns the decayed peak throughput and the current throughput.
func (c *clone) capacityBps(now time.Time) (peak, current float64) {
	tx, rx := c.sampleRates(now, time.Second)
	c.rateMu.Lock()
	defer c.rateMu.Unlock()
	peak = c.peakBps
	if !c.peakAt.IsZero() {
		peak *= decayFactor(now.Sub(c.peakAt), capacityHalfLife)
	}
	return peak, tx + rx
}

func (c *clone) resetStats(now time.Time) {
	c.txBytes.Store(0)
	c.rxBytes.Store(0)
	c.totalConns.Store(0)
	c.rateMu.Lock()
	c.txBps, c.rxBps = 0, 0
	c.peakBps, c.peakAt = 0, time.Time{}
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
