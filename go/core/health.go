package core

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"golang.org/x/crypto/ssh"
)

// healthOutcome is the result of evaluating one health check for a clone.
// RequestReconnect is true only when the configured failure threshold has been
// reached and preserving the degraded tunnel is disabled. ReconnectSuppressed
// records the default policy: mark the tunnel degraded but keep it operational.
type healthOutcome struct {
	State                   HealthState
	Failures                int
	Successes               int
	FailureThresholdReached bool
	RequestReconnect        bool
	ReconnectSuppressed     bool
	Recovered               bool
	Degraded                bool
	TimedOut                bool
	Reason                  string
}

func (c *clone) stabilityConfig() Config {
	if c != nil && c.engine != nil {
		return c.engine.config()
	}
	return defaultConfig()
}

func (c *clone) healthCheckTimeout() time.Duration {
	if c != nil && c.healthTimeoutOverride > 0 {
		return c.healthTimeoutOverride
	}
	return c.stabilityConfig().healthCheckTimeout()
}

func (c *clone) healthFailuresBeforeReconnect() int {
	return c.stabilityConfig().healthFailuresBeforeReconnect()
}

func (c *clone) healthSuccessesToRecover() int {
	return c.stabilityConfig().healthSuccessesToRecover()
}

func (c *clone) reconnectCooldown() time.Duration {
	return c.stabilityConfig().reconnectCooldown()
}

func (c *clone) preserveDegradedTunnel() bool {
	if c == nil || c.engine == nil {
		return true
	}
	return c.engine.config().PreserveDegradedTunnel
}

func (c *clone) mainConnectionTimeout() time.Duration {
	return c.stabilityConfig().mainConnectionTimeout()
}

func (c *clone) healthCheckInterval() time.Duration {
	if c != nil && c.probeIntervalOverride > 0 {
		return c.probeIntervalOverride
	}
	secs := c.stabilityConfig().KeepAliveSeconds
	if secs < 1 {
		secs = 1
	}
	interval := time.Duration(secs) * time.Second
	if interval < minProbeInterval {
		interval = minProbeInterval
	}
	return interval
}

// newHealthCheckContext creates a child deadline with an independent lifetime.
// Cancelling or timing it out never cancels the clone's parent session context;
// manual shutdown still propagates through the parent.
func (c *clone) newHealthCheckContext() (context.Context, context.CancelFunc) {
	base := context.Background()
	if c != nil && c.ctx != nil {
		base = c.ctx
	}
	return context.WithTimeout(base, c.healthCheckTimeout())
}

func (c *clone) noteHealthCheckTimestamp(err error) {
	c.mu.Lock()
	c.lastHealthCheckAt = time.Now()
	if err != nil {
		c.lastHealthCheckErr = c.safeErrText(err)
	} else {
		c.lastHealthCheckErr = ""
	}
	c.mu.Unlock()
}

func (c *clone) recordHealthSuccess() (recovered bool, state HealthState, failures, successes int) {
	threshold := c.healthSuccessesToRecover()
	if threshold < 1 {
		threshold = 1
	}
	c.mu.Lock()
	c.healthFailures = 0
	c.healthSuccesses++
	if c.healthSuccesses > threshold {
		c.healthSuccesses = threshold
	}
	successes = c.healthSuccesses
	state = c.state
	c.mu.Unlock()
	if state == StateDegraded && successes >= threshold {
		recovered = true
		c.setState(StateHealthy, "")
		c.mu.Lock()
		c.healthFailures = 0
		c.healthSuccesses = 0
		c.mu.Unlock()
	}
	return recovered, c.stateNow(), 0, successes
}

// recordTrafficLiveness feeds real proxied traffic into the same health state.
// A successful proxied channel is positive evidence that the DNS/SSH transport
// is alive, so it resets the failure streak and also counts towards recovery.
func (c *clone) recordTrafficLiveness() {
	threshold := c.healthSuccessesToRecover()
	if threshold < 1 {
		threshold = 1
	}
	c.mu.Lock()
	c.healthFailures = 0
	recovered := false
	if c.state == StateDegraded {
		c.healthSuccesses++
		if c.healthSuccesses >= threshold {
			c.healthSuccesses = 0
			recovered = true
		}
	} else {
		c.healthSuccesses = 0
	}
	c.mu.Unlock()
	if recovered {
		c.setState(StateHealthy, "")
		c.logEvent("info", "clone_recovered", "reason=successful_real_traffic")
	}
}

// evaluateHealthCheck applies one diagnostic probe result to the clone state
// machine. It never tears down the active session itself: at the threshold it
// only reports whether the caller should request a reconnect, and the default
// preserve policy keeps degraded tunnels operational.
func (c *clone) evaluateHealthCheck(err error) healthOutcome {
	if c == nil {
		return healthOutcome{}
	}
	if c.ctx != nil && c.ctx.Err() != nil {
		return healthOutcome{State: c.stateNow()}
	}
	c.noteHealthCheckTimestamp(err)

	if err == nil || isTargetChannelError(err) {
		recovered, state, failures, successes := c.recordHealthSuccess()
		if err != nil {
			event, class := classifyProbeFailure(err)
			c.logEvent("debug", "health_check_transport_reachable",
				"classification=%s event=%s phase=health_check action=transport_operational detail=%q",
				class, event, c.safeErrText(err))
		}
		if recovered {
			c.logEvent("info", "clone_recovered", "reason=successful_health_checks failures=%d", failures)
		}
		return healthOutcome{
			State:     state,
			Failures:  failures,
			Successes: successes,
			Recovered: recovered,
		}
	}

	interval := c.healthCheckInterval()
	window := interval * 2
	if window > 30*time.Second {
		window = 30 * time.Second
	}
	if c.recentSuccess(window) {
		// A diagnostic probe timing out is congestion, not a dead transport,
		// when a real proxied channel succeeded within the recent window.
		recovered, state, failures, successes := c.recordHealthSuccess()
		c.logEvent("debug", "recent_proxied_traffic_detected",
			"window_ms=%d classification=recent_proxied_traffic", window.Milliseconds())
		c.logEvent("info", "probe_ignored_due_to_working_traffic",
			"classification=keep_alive_timeout_ignored failures=%d detail=%q",
			failures, c.safeErrText(err))
		if recovered {
			c.logEvent("info", "clone_recovered", "reason=recent_real_traffic failures=%d", failures)
		}
		return healthOutcome{
			State:     state,
			Failures:  failures,
			Successes: successes,
			Recovered: recovered,
		}
	}

	failThreshold := c.healthFailuresBeforeReconnect()
	preserve := c.preserveDegradedTunnel()
	timedOut := isHealthCheckTimeout(err)

	c.mu.Lock()
	c.healthFailures++
	c.healthSuccesses = 0
	failures := c.healthFailures
	state := c.state
	c.lastErr = c.safeErrText(err)
	c.mu.Unlock()

	event, class := classifyProbeFailure(err)
	c.logEvent("warn", event,
		"classification=%s consecutive_failures=%d/%d timeout=%t detail=%q",
		class, failures, failThreshold, timedOut, c.safeErrText(err))

	out := healthOutcome{
		State:    state,
		Failures: failures,
		TimedOut: timedOut,
		Reason: fmt.Sprintf("health check failures reached %d/%d (%s): %s",
			failures, failThreshold, class, c.safeErrText(err)),
	}

	degradeAt := 2
	if failThreshold < degradeAt {
		degradeAt = failThreshold
	}
	if failures >= degradeAt && state == StateHealthy {
		c.setState(StateDegraded, c.safeErrText(err))
		state = StateDegraded
		out.State = state
		out.Degraded = true
		c.logEvent("warn", "clone_degraded",
			"classification=%s consecutive_failures=%d/%d state=%s detail=%q",
			class, failures, failThreshold, string(state), c.safeErrText(err))
	}

	if failures >= failThreshold {
		out.FailureThresholdReached = true
		if preserve {
			out.ReconnectSuppressed = true
			c.logEvent("warn", "reconnect_suppressed_operational",
				"classification=%s consecutive_failures=%d/%d state=%s reason=preserve_degraded_tunnel",
				class, failures, failThreshold, string(c.stateNow()))
		} else {
			out.RequestReconnect = true
		}
	}

	out.State = c.stateNow()
	return out
}

func (c *clone) healthStats() (failures, successes int, lastCheck time.Time, lastErr string) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.healthFailures, c.healthSuccesses, c.lastHealthCheckAt, c.lastHealthCheckErr
}

func isHealthCheckTimeout(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, errDialTimeout) {
		return true
	}
	return isTimeoutError(err, nil)
}

// classifyProbeFailure maps a failed diagnostic probe to a redacted,
// machine-readable event and classification. Target/ACL rejections from sshd
// prove the DNS/SSH transport is alive and are logged separately from
// transport-layer timeouts and failures.
func classifyProbeFailure(err error) (event, classification string) {
	if err == nil {
		return "health_check_ok", "none"
	}
	if isHealthCheckTimeout(err) {
		return "keep_alive_timeout", "keep_alive_timeout"
	}
	var oce *ssh.OpenChannelError
	if errors.As(err, &oce) {
		if oce.Reason == ssh.ConnectionFailed {
			return "target_unreachable", "target_unreachable"
		}
		return "ssh_channel_rejected", "ssh_channel_rejected"
	}
	text := strings.ToLower(err.Error())
	switch {
	case strings.Contains(text, "resolve resolver host") ||
		strings.Contains(text, "resolver address") ||
		strings.Contains(text, "lookup ") ||
		strings.Contains(text, "no such host") ||
		strings.Contains(text, "doh ") ||
		strings.Contains(text, "dot ") ||
		strings.Contains(text, "udp resolver") ||
		(strings.Contains(text, "dial udp") && strings.Contains(text, "dns")):
		return "dns_transport_failure", "dns_transport_failure"
	case strings.Contains(text, "kcp") || strings.Contains(text, "smux") ||
		strings.Contains(text, "noise") || strings.Contains(text, "dnstt"):
		return "noise_kcp_transport_failure", "noise_kcp_transport_failure"
	case strings.Contains(text, "use of closed network connection") ||
		strings.Contains(text, "broken pipe") || strings.Contains(text, "connection reset") ||
		strings.Contains(text, "eof"):
		return "transport_failure", "transport_failure"
	case strings.Contains(text, "rejected") || strings.Contains(text, "channel"):
		return "ssh_channel_rejected", "ssh_channel_rejected"
	case strings.Contains(text, "not connected"):
		return "session_disconnected", "session_disconnected"
	default:
		return "health_check_failure", "transport_failure"
	}
}

func classifyHealthProbeError(err error) string {
	_, class := classifyProbeFailure(err)
	return class
}

// classifyConnectError names the failing transport phase without exposing any
// credentials. The event names let diagnostics distinguish resolver timeouts,
// Noise/SSH handshake timeouts, KCP failures and generic transport failures.
func classifyConnectError(err error) string {
	if err == nil {
		return "connect_ok"
	}
	text := strings.ToLower(err.Error())
	timeout := isHealthCheckTimeout(err)
	switch {
	case strings.Contains(text, "resolve resolver host") ||
		strings.Contains(text, "resolver address") ||
		strings.Contains(text, "lookup ") ||
		strings.Contains(text, "no such host") ||
		strings.Contains(text, "no addresses for") ||
		strings.Contains(text, "doh ") ||
		strings.Contains(text, "dot ") ||
		strings.Contains(text, "udp resolver") ||
		strings.Contains(text, "dial udp"):
		if timeout {
			return "dns_transport_timeout"
		}
		return "dns_transport_failure"
	case strings.Contains(text, "ssh handshake") && timeout:
		return "ssh_handshake_timeout"
	case strings.Contains(text, "ssh handshake"):
		return "ssh_handshake_failure"
	case (strings.Contains(text, "noise handshake") || strings.Contains(text, "dnstt")) && timeout:
		return "noise_transport_timeout"
	case strings.Contains(text, "noise handshake") || strings.Contains(text, "dnstt"):
		return "noise_transport_failure"
	case strings.Contains(text, "kcp") || strings.Contains(text, "smux"):
		return "noise_kcp_transport_failure"
	case timeout:
		return "transport_timeout"
	case strings.Contains(text, "use of closed network connection") ||
		strings.Contains(text, "broken pipe") || strings.Contains(text, "connection reset") ||
		strings.Contains(text, "eof"):
		return "noise_kcp_transport_failure"
	default:
		return "transport_failure"
	}
}

func (c *clone) safeErrText(err error) string {
	if err == nil {
		return ""
	}
	return c.redactSecrets(err.Error())
}

func (c *clone) redactSecrets(text string) string {
	if c == nil || text == "" {
		return text
	}
	secrets := []string{c.cfg.SSHPassword, c.cfg.SSHPrivateKey}
	for _, line := range strings.Split(c.cfg.SSHPrivateKey, "\n") {
		line = strings.TrimSpace(line)
		if len(line) >= 8 {
			secrets = append(secrets, line)
		}
	}
	for _, secret := range secrets {
		if len(secret) < 3 {
			continue
		}
		text = strings.ReplaceAll(text, secret, "[redacted]")
	}
	return text
}

func (c *clone) logEvent(level, event, format string, args ...any) {
	if c == nil || c.engine == nil || c.engine.logs == nil {
		return
	}
	detail := strings.TrimSpace(fmt.Sprintf(format, args...))
	detail = c.redactSecrets(detail)
	resolver := c.currentResolverKey()
	resolverName := resolver
	for _, r := range c.cfg.Resolvers {
		if resolverKey(r) == resolver {
			if name := strings.TrimSpace(r.Name); name != "" {
				resolverName = name
			}
			break
		}
	}
	msg := fmt.Sprintf("tunnel_id=%s event=%s time=%s", c.cfg.ID, event, time.Now().UTC().Format(time.RFC3339Nano))
	if resolverName != "" {
		msg += " resolver=" + resolverName
	}
	if detail != "" {
		msg += " " + detail
	}
	c.engine.logs.add(level, scopeFor(c.cfg.Name), msg)
}
