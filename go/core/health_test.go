package core

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

func newHealthTestEnv(t *testing.T, mutate func(*Config)) (*Engine, *clone) {
	t.Helper()
	cfg := defaultConfig()
	cfg.Clones = []CloneConfig{{
		ID:      "clone-1",
		Name:    "clone-1",
		Enabled: true,
	}}
	if mutate != nil {
		mutate(&cfg)
	}
	e := &Engine{
		cfg:       cfg,
		running:   true,
		clones:    make(map[string]*clone),
		resolvers: newResolverPool(nil),
		logs:      newLogRing(200, "debug"),
	}
	e.resolvers.eng = e
	e.resolvers.syncConfig(cfg)
	parent, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	c := newClone(e, parent, cfg.Clones[0])
	c.ctx = parent
	c.cancel = cancel
	c.setState(StateHealthy, "")
	e.clones[c.cfg.ID] = c
	e.order = []string{c.cfg.ID}
	return e, c
}

func TestStabilityConfigDefaultsClampingAndFingerprint(t *testing.T) {
	cfg, err := parseConfig(`{"clones":[]}`)
	if err != nil {
		t.Fatalf("parseConfig: %v", err)
	}
	if cfg.HealthCheckTimeoutSec != 15 ||
		cfg.HealthCheckFailuresBeforeReconnect != 5 ||
		cfg.HealthCheckSuccessesToRecover != 2 ||
		cfg.ReconnectCooldownSec != 30 ||
		!cfg.PreserveDegradedTunnel ||
		cfg.MainConnectionTimeoutSec != 60 {
		t.Fatalf("unexpected stability defaults: %+v", cfg)
	}
	if got := cfg.healthCheckTimeout(); got != 15*time.Second {
		t.Fatalf("healthCheckTimeout() = %s, want 15s", got)
	}

	// Missing fields in older persisted documents keep backward-compatible
	// defaults, while explicit values are clamped to safe bounds.
	clamped, err := parseConfig(`{"healthCheckTimeoutSec":1,"healthCheckFailuresBeforeReconnect":1,"healthCheckSuccessesToRecover":99,"reconnectCooldownSec":1,"mainConnectionTimeoutSec":1,"clones":[]}`)
	if err != nil {
		t.Fatalf("parseConfig clamped: %v", err)
	}
	if clamped.HealthCheckTimeoutSec != 3 ||
		clamped.HealthCheckFailuresBeforeReconnect != 2 ||
		clamped.HealthCheckSuccessesToRecover != 10 ||
		clamped.ReconnectCooldownSec != 5 ||
		clamped.MainConnectionTimeoutSec != 10 {
		t.Fatalf("stability fields not clamped: %+v", clamped)
	}
	disabled, err := parseConfig(`{"preserveDegradedTunnel":false,"clones":[]}`)
	if err != nil {
		t.Fatalf("parseConfig preserve false: %v", err)
	}
	if disabled.PreserveDegradedTunnel {
		t.Fatal("explicit preserveDegradedTunnel=false must be preserved")
	}

	base := defaultConfig()
	changes := map[string]func(*Config){
		"timeout":          func(c *Config) { c.HealthCheckTimeoutSec = 25 },
		"failure threshold": func(c *Config) { c.HealthCheckFailuresBeforeReconnect = 7 },
		"recovery successes": func(c *Config) { c.HealthCheckSuccessesToRecover = 3 },
		"cooldown":         func(c *Config) { c.ReconnectCooldownSec = 45 },
		"preserve":         func(c *Config) { c.PreserveDegradedTunnel = false },
		"main timeout":     func(c *Config) { c.MainConnectionTimeoutSec = 90 },
	}
	for name, mutate := range changes {
		changed := base
		mutate(&changed)
		if base.transportFingerprint() != changed.transportFingerprint() {
			t.Errorf("stability change %q must not alter transport fingerprint", name)
		}
	}
}

func TestHealthSingleFailureDoesNotReconnect(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	out := c.evaluateHealthCheck(context.DeadlineExceeded)
	if out.RequestReconnect || out.FailureThresholdReached || out.ReconnectSuppressed {
		t.Fatalf("single failure must not request reconnect: %+v", out)
	}
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state after one failure = %q, want %q", got, StateHealthy)
	}
	if failures, _, _, _ := c.healthStats(); failures != 1 {
		t.Fatalf("health failures = %d, want 1", failures)
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
		t.Fatalf("reconnect gate accepted %d requests after one failure", accepted)
	}
}

func TestHealthFourFailuresDoNotReconnect(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	for i := 0; i < 4; i++ {
		out := c.evaluateHealthCheck(context.DeadlineExceeded)
		if out.RequestReconnect || out.FailureThresholdReached {
			t.Fatalf("failure %d/%d must not request reconnect: %+v", i+1, 4, out)
		}
		if i >= 1 {
			if got := c.stateNow(); got != StateDegraded {
				t.Fatalf("state after %d failures = %q, want %q", i+1, got, StateDegraded)
			}
		}
	}
	if failures, _, _, _ := c.healthStats(); failures != 4 {
		t.Fatalf("health failures = %d, want 4", failures)
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
		t.Fatalf("reconnect gate accepted %d requests after four failures", accepted)
	}
}

func TestHealthFiveFailuresRequestsReconnectPerPolicy(t *testing.T) {
	t.Run("preserve degraded tunnel suppresses reconnect", func(t *testing.T) {
		_, c := newHealthTestEnv(t, nil)
		var out healthOutcome
		for i := 0; i < 5; i++ {
			out = c.evaluateHealthCheck(context.DeadlineExceeded)
			if i < 4 && (out.RequestReconnect || out.FailureThresholdReached) {
				t.Fatalf("failure %d requested reconnect before threshold: %+v", i+1, out)
			}
		}
		if !out.FailureThresholdReached {
			t.Fatal("fifth failure did not reach the reconnect threshold")
		}
		if out.RequestReconnect {
			t.Fatal("preserve policy must not request a health-driven reconnect")
		}
		if !out.ReconnectSuppressed {
			t.Fatal("preserve policy must record that reconnect was suppressed")
		}
		if got := c.stateNow(); got != StateDegraded {
			t.Fatalf("state = %q, want %q", got, StateDegraded)
		}
		if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
			t.Fatalf("reconnect gate accepted %d requests under preserve policy", accepted)
		}
	})

	t.Run("policy disabled requests reconnect at fifth failure", func(t *testing.T) {
		_, c := newHealthTestEnv(t, func(cfg *Config) {
			cfg.PreserveDegradedTunnel = false
		})
		for i := 0; i < 4; i++ {
			out := c.evaluateHealthCheck(context.DeadlineExceeded)
			if out.RequestReconnect {
				t.Fatalf("failure %d requested reconnect before fifth failure", i+1)
			}
		}
		out := c.evaluateHealthCheck(context.DeadlineExceeded)
		if !out.FailureThresholdReached || !out.RequestReconnect || out.ReconnectSuppressed {
			t.Fatalf("fifth failure outcome = %+v, want RequestReconnect without suppression", out)
		}
		if !c.awaitReconnectPermit(out.Reason, false) {
			t.Fatal("reconnect permit should be accepted for the first request")
		}
		if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 1 {
			t.Fatalf("reconnect gate accepted = %d, want 1", accepted)
		}
	})

	t.Run("threshold is configurable", func(t *testing.T) {
		_, c := newHealthTestEnv(t, func(cfg *Config) {
			cfg.PreserveDegradedTunnel = false
			cfg.HealthCheckFailuresBeforeReconnect = 3
		})
		for i := 0; i < 2; i++ {
			if out := c.evaluateHealthCheck(context.DeadlineExceeded); out.RequestReconnect {
				t.Fatalf("failure %d requested reconnect below configured threshold 3", i+1)
			}
		}
		if out := c.evaluateHealthCheck(context.DeadlineExceeded); !out.RequestReconnect {
			t.Fatalf("third failure did not honor configured threshold: %+v", out)
		}
	})
}

func TestHealthTwoSuccessesRestoreConnected(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	for i := 0; i < 3; i++ {
		c.evaluateHealthCheck(context.DeadlineExceeded)
	}
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state = %q, want %q before recovery", got, StateDegraded)
	}

	out := c.evaluateHealthCheck(nil)
	if out.Recovered {
		t.Fatal("one successful check must not restore healthy")
	}
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state after one success = %q, want %q", got, StateDegraded)
	}
	if _, successes, _, _ := c.healthStats(); successes != 1 {
		t.Fatalf("health successes = %d, want 1", successes)
	}

	out = c.evaluateHealthCheck(nil)
	if !out.Recovered {
		t.Fatal("second consecutive success should restore healthy")
	}
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state after two successes = %q, want %q", got, StateHealthy)
	}
	if failures, _, _, _ := c.healthStats(); failures != 0 {
		t.Fatalf("health failures = %d after recovery, want 0", failures)
	}

	// A failed check between successes resets the streak.
	c.evaluateHealthCheck(context.DeadlineExceeded)
	c.evaluateHealthCheck(context.DeadlineExceeded)
	c.evaluateHealthCheck(nil)
	c.evaluateHealthCheck(context.DeadlineExceeded)
	c.evaluateHealthCheck(nil)
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("non-consecutive successes restored state %q too early", got)
	}
	c.evaluateHealthCheck(nil)
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("two consecutive successes after reset did not restore state: %q", got)
	}
}

func TestSuccessfulTrafficPreventsFalseDeadDecision(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	c.markTraffic() // real proxied channel proves liveness

	for i := 0; i < 6; i++ {
		out := c.evaluateHealthCheck(context.DeadlineExceeded)
		if out.Degraded || out.RequestReconnect || out.FailureThresholdReached {
			t.Fatalf("probe timeout after recent real traffic caused health change at check %d: %+v", i+1, out)
		}
		if got := c.stateNow(); got != StateHealthy {
			t.Fatalf("state = %q after traffic-backed probe timeout, want %q", got, StateHealthy)
		}
	}
	if failures, _, _, _ := c.healthStats(); failures != 0 {
		t.Fatalf("health failures = %d after traffic-backed timeouts, want 0", failures)
	}

	c.lastSuccess.Store(0)
	c.evaluateHealthCheck(context.DeadlineExceeded)
	c.evaluateHealthCheck(context.DeadlineExceeded)
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state = %q, want degraded after two failures", got)
	}
	c.markTraffic()
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state = %q after one success, want degraded until recovery streak completes", got)
	}
	c.markTraffic()
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state = %q after two successful traffic events, want healthy", got)
	}
}

func TestTargetChannelFailureKeepsCloneHealthyAndDoesNotReconnect(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	err := &ssh.OpenChannelError{Reason: ssh.ConnectionFailed, Message: "connect failed"}
	for i := 0; i < 6; i++ {
		out := c.evaluateHealthCheck(err)
		if out.Degraded || out.RequestReconnect || out.FailureThresholdReached {
			t.Fatalf("unreachable keep-alive target changed health at check %d: %+v", i+1, out)
		}
	}
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state = %q, want healthy", got)
	}
	if failures, _, _, _ := c.healthStats(); failures != 0 {
		t.Fatalf("health failures = %d, want 0", failures)
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
		t.Fatalf("target channel rejection accepted %d reconnects", accepted)
	}
}

func TestByteTrafficOnExistingChannelCountsAsLiveness(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	// Active transfer on an already established proxied channel updates the
	// atomic liveness timestamp without resetting the failure streak.
	c.evaluateHealthCheck(context.DeadlineExceeded)
	c.evaluateHealthCheck(context.DeadlineExceeded)
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state = %q, want degraded before traffic liveness", got)
	}
	c.touchTraffic()
	out := c.evaluateHealthCheck(context.DeadlineExceeded)
	if out.Degraded || out.RequestReconnect || out.FailureThresholdReached {
		t.Fatalf("probe timeout with byte traffic degraded clone: %+v", out)
	}
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("one traffic-backed check should keep recovery streak at 1, state=%q", got)
	}
	c.touchTraffic()
	if out := c.evaluateHealthCheck(context.DeadlineExceeded); !out.Recovered {
		t.Fatalf("second traffic-backed check did not recover clone: %+v", out)
	}
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state after two traffic-backed checks = %q, want healthy", got)
	}
}

func TestManualStopIsFinalUnderConcurrentReconnectRequests(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	c.installSession(&cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"})
	c.setState(StateHealthy, "")

	var wg sync.WaitGroup
	start := make(chan struct{})
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			if i%2 == 0 {
				c.requestReconnect("concurrent_manual_stop", true)
			} else {
				c.reconnectOnNetworkChange()
			}
		}(i)
	}
	close(start)
	c.stop()
	wg.Wait()

	if got := c.stateNow(); got != StateStopped {
		t.Fatalf("state after manual stop = %q, want stopped", got)
	}
	if c.requestReconnect("after_manual_stop", true) {
		t.Fatal("post-stop reconnect request was accepted")
	}
	if c.reconnectOnNetworkChange() {
		t.Fatal("post-stop network change was accepted")
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted > 1 {
		t.Fatalf("reconnect gate accepted %d overlapping cycles, want at most 1", accepted)
	}
}

func TestHealthMonitorProbeTimeoutWithRecentTrafficDoesNotDegrade(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	sess := &cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"}
	c.installSession(sess)
	c.healthTimeoutOverride = 20 * time.Millisecond
	c.probeIntervalOverride = 5 * time.Millisecond
	c.probeFunc = func(ctx context.Context) error {
		// Simulate real proxied traffic succeeding while the diagnostic probe
		// times out on a congested path.
		c.lastSuccess.Store(time.Now().UnixNano())
		return context.DeadlineExceeded
	}
	done := make(chan string, 1)
	go func() { done <- c.runHealthMonitor(sess) }()
	time.Sleep(60 * time.Millisecond)
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("state = %q, want healthy while traffic is recent", got)
	}
	if failures, _, _, _ := c.healthStats(); failures != 0 {
		t.Fatalf("health failures = %d, want 0 when traffic is recent", failures)
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
		t.Fatalf("recent-traffic probe timeout accepted %d reconnects", accepted)
	}
	c.cancel()
	select {
	case reason := <-done:
		if reason != "" {
			t.Fatalf("canceled monitor returned reconnect reason %q", reason)
		}
	case <-time.After(time.Second):
		t.Fatal("health monitor did not exit after cancellation")
	}
}

func TestHealthCheckContextTimeoutDoesNotCancelParentTunnel(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	sess := &cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"}
	c.installSession(sess)
	c.healthTimeoutOverride = 20 * time.Millisecond
	c.probeIntervalOverride = 3 * time.Millisecond
	probeTimedOut := make(chan struct{}, 1)
	c.probeFunc = func(ctx context.Context) error {
		select {
		case <-ctx.Done():
			select {
			case probeTimedOut <- struct{}{}:
			default:
			}
			return ctx.Err()
		case <-time.After(time.Second):
			return nil
		}
	}

	done := make(chan string, 1)
	go func() { done <- c.runHealthMonitor(sess) }()

	deadline := time.Now().Add(2 * time.Second)
	for {
		failures, _, _, _ := c.healthStats()
		if failures >= 5 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("health monitor did not accumulate five timed-out checks")
		}
		time.Sleep(2 * time.Millisecond)
	}

	select {
	case <-probeTimedOut:
	default:
		t.Fatal("health check context did not reach its own deadline")
	}
	if err := c.ctx.Err(); err != nil {
		t.Fatalf("parent tunnel context was canceled by health-check timeout: %v", err)
	}
	if got := c.stateNow(); got != StateDegraded {
		t.Fatalf("state = %q, want degraded while tunnel stays operational", got)
	}
	c.mu.RLock()
	activeSess := c.sess
	c.mu.RUnlock()
	if activeSess != sess {
		t.Fatal("health-check timeout detached the active session")
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 0 {
		t.Fatalf("health-check timeout requested %d reconnects under preserve policy", accepted)
	}

	c.cancel()
	select {
	case reason := <-done:
		if reason != "" {
			t.Fatalf("canceled monitor returned reconnect reason %q", reason)
		}
	case <-time.After(time.Second):
		t.Fatal("health monitor did not exit after parent cancellation")
	}
}

func TestMultipleReconnectRequestsProduceOneReconnect(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	const requests = 24
	var wg sync.WaitGroup
	start := make(chan struct{})
	for i := 0; i < requests; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			c.requestReconnect("simultaneous_test", true)
		}()
	}
	close(start)
	wg.Wait()

	req, accepted, coalesced, blocked, inFlight := c.reconnect.stats()
	if req != requests {
		t.Fatalf("gate requests = %d, want %d", req, requests)
	}
	if accepted != 1 {
		t.Fatalf("accepted reconnects = %d, want 1", accepted)
	}
	if coalesced != requests-1 {
		t.Fatalf("coalesced requests = %d, want %d", coalesced, requests-1)
	}
	if blocked != 0 {
		t.Fatalf("blocked requests = %d, want 0", blocked)
	}
	if !inFlight {
		t.Fatal("gate should remain in-flight until the session is installed")
	}
	if len(c.notify) != 1 {
		t.Fatalf("queued supervisor notifications = %d, want 1", len(c.notify))
	}
}

func TestReconnectCooldownRespected(t *testing.T) {
	cooldown := 30 * time.Second
	now := time.Unix(1_700_000_000, 0)
	gate := reconnectGate{now: func() time.Time { return now }}
	gate.markSessionInstalled()

	res := gate.request(cooldown, "probe_failure", false)
	if res.Kind != reconnectBlockedByCooldown {
		t.Fatalf("probe request inside cooldown kind = %v, want blocked", res.Kind)
	}
	if res.RetryAfter != cooldown {
		t.Fatalf("retry after = %s, want %s", res.RetryAfter, cooldown)
	}

	now = now.Add(cooldown - time.Second)
	res = gate.request(cooldown, "probe_failure", false)
	if res.Kind != reconnectBlockedByCooldown {
		t.Fatalf("probe request one second before cooldown expiry kind = %v, want blocked", res.Kind)
	}
	if res.RetryAfter != time.Second {
		t.Fatalf("retry after = %s, want 1s", res.RetryAfter)
	}

	// A genuinely terminated SSH session bypasses cooldown and is accepted
	// immediately; a concurrent request coalesces onto that cycle.
	res = gate.request(cooldown, "session_terminated", true)
	if res.Kind != reconnectAccepted {
		t.Fatalf("hard-evidence request inside cooldown kind = %v, want accepted", res.Kind)
	}

	res = gate.request(cooldown, "duplicate_network_change", true)
	if res.Kind != reconnectCoalesced {
		t.Fatalf("concurrent request kind = %v, want coalesced", res.Kind)
	}
	if res.Reason != "session_terminated" {
		t.Fatalf("coalesced request active reason = %q", res.Reason)
	}

	gate.markSessionInstalled()
	now = now.Add(10 * time.Second)
	if res = gate.request(cooldown, "another_probe", false); res.Kind != reconnectBlockedByCooldown {
		t.Fatalf("probe request 10s after new session kind = %v, want blocked by fresh cooldown", res.Kind)
	}
	_, accepted, coalesced, blocked, _ := gate.stats()
	if accepted != 1 || coalesced != 1 || blocked != 3 {
		t.Fatalf("gate stats accepted=%d coalesced=%d blocked=%d, want 1/1/3", accepted, coalesced, blocked)
	}
}

func TestGenuineSessionFailureBypassesReconnectCooldown(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	c.installSession(&cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"})
	c.setState(StateHealthy, "")
	c.reconnect.markSessionInstalled() // fresh session is inside its cooldown window

	done := make(chan bool, 1)
	go func() { done <- c.awaitReconnectPermit("session_terminated", true) }()
	select {
	case ok := <-done:
		if !ok {
			t.Fatal("genuine session failure did not receive a reconnect permit")
		}
	case <-time.After(500 * time.Millisecond):
		c.cancel()
		t.Fatal("genuine session failure waited for the probe cooldown instead of reconnecting")
	}
}

func TestManualDisconnectDoesNotAutoReconnect(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	c.installSession(&cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"})
	c.setState(StateHealthy, "")

	if c.requestReconnect("before_disconnect", false) != true {
		t.Fatal("initial reconnect request should be accepted")
	}
	c.stop()
	if got := c.stateNow(); got != StateStopped {
		t.Fatalf("state after manual disconnect = %q, want %q", got, StateStopped)
	}
	if c.requestReconnect("after_disconnect", true) {
		t.Fatal("reconnect request after manual disconnect was accepted")
	}
	if c.awaitReconnectPermit("after_disconnect", true) {
		t.Fatal("reconnect permit after manual disconnect was accepted")
	}
	if c.reconnectOnNetworkChange() {
		t.Fatal("network change after manual disconnect requested reconnect")
	}
	if _, accepted, _, _, _ := c.reconnect.stats(); accepted != 1 {
		t.Fatalf("accepted reconnect requests = %d, want only the pre-disconnect request", accepted)
	}
}

func TestSessionTerminationIsGenuineFailureEvidence(t *testing.T) {
	_, c := newHealthTestEnv(t, nil)
	sess := &cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"}
	c.installSession(sess)
	c.setState(StateHealthy, "")

	c.onSessionTerminated(sess, errors.New("kcp: use of closed network connection"))
	if got := c.stateNow(); got != StateDisconnected {
		t.Fatalf("state after real session termination = %q, want %q", got, StateDisconnected)
	}
	reason := c.takeSessionFailure()
	if reason == "" {
		t.Fatal("session termination did not record a reconnect reason")
	}
	if len(c.notify) != 1 {
		t.Fatalf("session termination queued %d notifications, want 1", len(c.notify))
	}
	if !c.awaitReconnectPermit(reason, true) {
		t.Fatal("genuine session failure did not receive a reconnect permit")
	}

	_, c2 := newHealthTestEnv(t, nil)
	sess2 := &cloneSession{resolver: "test", resolverKey: "udp|127.0.0.1:53"}
	c2.installSession(sess2)
	c2.setState(StateHealthy, "")
	c2.closeSession()
	c2.onSessionTerminated(sess2, errors.New("use of closed network connection"))
	if reason := c2.takeSessionFailure(); reason != "" {
		t.Fatalf("intentional close recorded failure reason %q", reason)
	}
	if got := c2.stateNow(); got != StateHealthy {
		t.Fatalf("intentional close changed diagnostic state to %q", got)
	}
}

func TestOneUnhealthyCloneDoesNotAffectHealthyClone(t *testing.T) {
	e, bad := newHealthTestEnv(t, nil)
	good := newClone(e, bad.ctx, CloneConfig{ID: "clone-2", Name: "clone-2", Enabled: true})
	good.ctx = bad.ctx
	good.setState(StateHealthy, "")
	good.installSession(&cloneSession{resolver: "good", resolverKey: "udp|127.0.0.1:53"})
	e.clones[good.cfg.ID] = good
	e.order = append(e.order, good.cfg.ID)

	for i := 0; i < 5; i++ {
		bad.evaluateHealthCheck(context.DeadlineExceeded)
	}
	if got := bad.stateNow(); got != StateDegraded {
		t.Fatalf("unhealthy clone state = %q, want degraded", got)
	}
	if got := good.stateNow(); got != StateHealthy {
		t.Fatalf("healthy clone state = %q, want healthy", got)
	}
	if _, accepted, _, _, _ := good.reconnect.stats(); accepted != 0 {
		t.Fatalf("healthy clone accepted %d reconnects because another clone degraded", accepted)
	}
	if len(good.notify) != 0 {
		t.Fatalf("healthy clone received %d notifications because another clone degraded", len(good.notify))
	}
	// Health-driven reconnect inside the configured threshold must not touch
	// the healthy clone or the current session either.
	bad.requestReconnect("degraded_clone_retry", true)
	if _, accepted, _, _, _ := good.reconnect.stats(); accepted != 0 {
		t.Fatal("reconnect request for one clone reached a healthy sibling")
	}
	good.mu.RLock()
	goodSess := good.sess
	good.mu.RUnlock()
	if goodSess == nil {
		t.Fatal("healthy clone session was detached by another clone's failure")
	}
}

func TestDuplicateNetworkChangeReconnectsOnce(t *testing.T) {
	primary := ResolverConfig{ID: "r1", Name: "r1", Type: "udp", Address: "1.1.1.1:53"}
	e, c := newHealthTestEnv(t, func(cfg *Config) {
		cfg.AutoReconnect = true
		cfg.Clones[0].Resolvers = []ResolverConfig{primary}
	})
	sess := &cloneSession{resolver: primary.Address, resolverKey: resolverKey(primary)}
	c.installSession(sess)
	c.setState(StateHealthy, "")
	c.reconnect.markSessionInstalled() // network change must bypass probe cooldown

	e.NotifyNetworkChange()
	e.NotifyNetworkChange()

	req, accepted, coalesced, _, inFlight := c.reconnect.stats()
	if req != 2 || accepted != 1 || coalesced != 1 || !inFlight {
		t.Fatalf("duplicate network change gate stats req=%d accepted=%d coalesced=%d inFlight=%t, want 2/1/1/true",
			req, accepted, coalesced, inFlight)
	}
	if len(c.notify) != 1 {
		t.Fatalf("duplicate network change queued %d notifications, want 1", len(c.notify))
	}
	c.mu.RLock()
	activeSess := c.sess
	state := c.state
	c.mu.RUnlock()
	if activeSess != sess || state != StateHealthy {
		t.Fatalf("network change tore down session synchronously: state=%q sess=%p", state, activeSess)
	}

	// A manual reconnect arriving while the queued cycle is in flight coalesces
	// instead of creating a second overlap.
	e.ReconnectAll()
	_, accepted, coalesced, _, _ = c.reconnect.stats()
	if accepted != 1 || coalesced != 2 {
		t.Fatalf("manual reconnect overlapped queued cycle: accepted=%d coalesced=%d", accepted, coalesced)
	}
}

func TestRecoverCloneOnlyTouchesTargetClone(t *testing.T) {
	primary := ResolverConfig{ID: "r1", Name: "r1", Type: "udp", Address: "1.1.1.1:53"}
	e, bad := newHealthTestEnv(t, func(cfg *Config) {
		cfg.Clones[0].Resolvers = []ResolverConfig{primary}
	})
	good := newClone(e, bad.ctx, CloneConfig{ID: "clone-2", Name: "clone-2", Enabled: true})
	good.ctx = bad.ctx
	badSess := &cloneSession{resolver: primary.Address, resolverKey: resolverKey(primary)}
	bad.installSession(badSess)
	bad.setState(StateDegraded, "probe timeout")
	good.installSession(&cloneSession{resolver: primary.Address, resolverKey: resolverKey(primary)})
	good.setState(StateHealthy, "")
	e.clones[good.cfg.ID] = good
	e.order = append(e.order, good.cfg.ID)

	if !e.RecoverClone(bad.cfg.ID) {
		t.Fatal("RecoverClone returned false for enabled clone")
	}
	if _, accepted, _, _, _ := bad.reconnect.stats(); accepted != 1 {
		t.Fatalf("recovered clone accepted %d reconnect requests, want 1", accepted)
	}
	if len(bad.notify) != 1 {
		t.Fatalf("recovered clone queued %d notifications, want 1", len(bad.notify))
	}
	if _, accepted, _, _, _ := good.reconnect.stats(); accepted != 0 {
		t.Fatalf("healthy clone accepted %d reconnect requests during sibling recovery", accepted)
	}
	if len(good.notify) != 0 {
		t.Fatalf("healthy clone queued %d notifications during sibling recovery", len(good.notify))
	}
	if good.stateNow() != StateHealthy {
		t.Fatalf("healthy clone state changed to %q", good.stateNow())
	}
	// RecoverClone requests the supervisor to reconnect; it must not tear down
	// the session synchronously from the caller's thread.
	bad.mu.RLock()
	badActive := bad.sess
	bad.mu.RUnlock()
	if badActive != badSess {
		t.Fatal("RecoverClone detached the session synchronously")
	}
}

func TestResolverProbeFailureDoesNotTearDownActiveTunnel(t *testing.T) {
	primary := ResolverConfig{ID: "r1", Name: "primary", Type: "udp", Address: "1.1.1.1:53"}
	fallback := ResolverConfig{ID: "r2", Name: "fallback", Type: "udp", Address: "8.8.8.8:53"}
	e, c := newHealthTestEnv(t, func(cfg *Config) {
		cfg.Clones[0].Resolvers = []ResolverConfig{primary, fallback}
	})
	c.installSession(&cloneSession{resolver: primary.Address, resolverKey: resolverKey(primary)})
	c.setState(StateHealthy, "")

	e.onResolverProbed(primary, false)
	if got := c.stateNow(); got != StateHealthy {
		t.Fatalf("active clone state changed to %q after background resolver probe failure", got)
	}
	if req, accepted, _, _, _ := c.reconnect.stats(); req != 0 || accepted != 0 {
		t.Fatalf("resolver probe triggered reconnect: requests=%d accepted=%d", req, accepted)
	}
	if len(c.notify) != 0 {
		t.Fatalf("resolver probe queued %d reconnect notifications", len(c.notify))
	}

	waitingCfg := e.cfg.Clones[0]
	waitingCfg.ID = "clone-2"
	waitingCfg.Name = "clone-2"
	waiting := newClone(e, c.ctx, waitingCfg)
	waiting.ctx = c.ctx
	waiting.setState(StateReconnecting, "backoff")
	e.clones[waiting.cfg.ID] = waiting
	e.order = append(e.order, waiting.cfg.ID)
	e.onResolverProbed(fallback, true)
	if _, accepted, _, _, _ := waiting.reconnect.stats(); accepted != 1 {
		t.Fatalf("resolver recovery accepted %d wakeups for waiting clone, want 1", accepted)
	}
}

func TestUpdateConfigStabilityPolicyKeepsActiveClone(t *testing.T) {
	const base = `{"strategy":"adaptive","clones":[{"id":"c1","name":"c1","enabled":true,"domain":"t.example","publicKey":"abcdef","resolvers":[{"id":"r1","name":"r1","address":"1.1.1.1:53","type":"udp"}]}]}`
	const tuned = `{"strategy":"adaptive","healthCheckTimeoutSec":25,"healthCheckFailuresBeforeReconnect":7,"healthCheckSuccessesToRecover":3,"reconnectCooldownSec":45,"preserveDegradedTunnel":false,"mainConnectionTimeoutSec":90,"clones":[{"id":"c1","name":"c1","enabled":true,"domain":"t.example","publicKey":"abcdef","resolvers":[{"id":"r1","name":"r1","address":"1.1.1.1:53","type":"udp"}]}]}`

	e, err := NewEngine(base)
	if err != nil {
		t.Fatalf("NewEngine: %v", err)
	}
	e.mu.Lock()
	e.running = true
	e.ctx = context.Background()
	e.clones = make(map[string]*clone)
	e.order = nil
	orig := newClone(e, e.ctx, e.cfg.Clones[0])
	e.clones[orig.cfg.ID] = orig
	e.order = []string{orig.cfg.ID}
	e.mu.Unlock()

	raw, err := e.UpdateConfig(tuned)
	if err != nil {
		t.Fatalf("UpdateConfig: %v", err)
	}
	if !strings.Contains(raw, `"kept":1`) || !strings.Contains(raw, `"restarted":0`) {
		t.Fatalf("stability update recycled the active clone: %s", raw)
	}
	if e.cloneByID("c1") != orig {
		t.Fatal("active clone instance was replaced by a stability-only config change")
	}
	cfg := e.config()
	if cfg.HealthCheckTimeoutSec != 25 || cfg.HealthCheckFailuresBeforeReconnect != 7 ||
		cfg.HealthCheckSuccessesToRecover != 3 || cfg.ReconnectCooldownSec != 45 ||
		cfg.PreserveDegradedTunnel || cfg.MainConnectionTimeoutSec != 90 {
		t.Fatalf("stability settings were not applied live: %+v", cfg)
	}
}

func TestResolverSingleTransientFailureDoesNotDegrade(t *testing.T) {
	r := ResolverConfig{ID: "r1", Name: "r1", Type: "udp", Address: "1.1.1.1:53"}
	cfg := Config{Clones: []CloneConfig{{Resolvers: []ResolverConfig{r}}}}
	pool := newResolverPool(nil)
	pool.syncConfig(cfg)
	key := resolverKey(r)

	pool.recordFailure(key, errors.New("i/o timeout"), true)
	if !pool.hasDegraded() {
		t.Fatal("single failure should still request a faster re-probe")
	}
	snap := pool.snapshotFor(r)
	if snap.State != "healthy" || snap.ConsecutiveFailures != 1 {
		t.Fatalf("single transient failure reported resolver %q (consecutive=%d): %+v", snap.State, snap.ConsecutiveFailures, snap)
	}

	pool.recordFailure(key, errors.New("i/o timeout"), true)
	snap = pool.snapshotFor(r)
	if snap.State != "degraded" || snap.ConsecutiveFailures != 2 {
		t.Fatalf("two consecutive failures did not degrade resolver: %+v", snap)
	}

	pool.recordSuccess(key, 25*time.Millisecond)
	snap = pool.snapshotFor(r)
	if snap.State != "healthy" || snap.ConsecutiveFailures != 0 {
		t.Fatalf("successful probe did not recover resolver: %+v", snap)
	}
}

func TestTransientResolverProbeBatchDoesNotDegradeAllAtOnce(t *testing.T) {
	poolResolvers := []ResolverConfig{
		{ID: "r1", Name: "r1", Type: "udp", Address: "1.1.1.1:53"},
		{ID: "r2", Name: "r2", Type: "udp", Address: "8.8.8.8:53"},
		{ID: "r3", Name: "r3", Type: "udp", Address: "9.9.9.9:53"},
	}
	cfg := Config{Clones: []CloneConfig{{Resolvers: poolResolvers}}}
	pool := newResolverPool(nil)
	pool.syncConfig(cfg)
	for _, r := range poolResolvers {
		pool.recordFailure(resolverKey(r), errors.New("i/o timeout"), true)
	}
	for _, snap := range pool.snapshot() {
		if snap.State != "healthy" {
			t.Fatalf("one missed probe in a batch degraded %s: %+v", snap.Name, snap)
		}
	}
	for _, r := range poolResolvers {
		pool.recordSuccess(resolverKey(r), 20*time.Millisecond)
	}
	for _, snap := range pool.snapshot() {
		if snap.State != "healthy" || snap.ConsecutiveFailures != 0 {
			t.Fatalf("recovered resolver %s remained unhealthy: %+v", snap.Name, snap)
		}
	}
}

func TestPingResolverDiagnosticsAreReadOnly(t *testing.T) {
	e, c := newHealthTestEnv(t, nil)
	c.setState(StateHealthy, "")
	r := ResolverConfig{ID: "dead", Name: "dead", Type: "udp", Address: "127.0.0.1:1"}

	out := pingResolver(e, r, 30*time.Millisecond)
	if out.OK {
		t.Fatal("ping to closed local UDP port unexpectedly reported reachable")
	}
	if out.Error == "" {
		t.Fatal("failed ping did not report an error")
	}
	e.resolvers.mu.Lock()
	statCount := len(e.resolvers.stats)
	stat, exists := e.resolvers.stats[resolverKey(r)]
	e.resolvers.mu.Unlock()
	if statCount != 0 || exists || stat != nil {
		t.Fatalf("ping mutated resolver registry: stats=%d entry=%+v", statCount, stat)
	}
	if c.stateNow() != StateHealthy {
		t.Fatalf("resolver ping changed clone state to %q", c.stateNow())
	}
}
