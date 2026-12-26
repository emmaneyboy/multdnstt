package core

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strings"
	"sync"
	"time"
)

// PingRequest is the JSON payload accepted by Engine.Ping.
type PingRequest struct {
	CloneID          string `json:"cloneId"`
	Target           string `json:"target"`
	TimeoutMs        int    `json:"timeoutMs"`
	IncludeResolvers bool   `json:"includeResolvers"`
	ResolversOnly    bool   `json:"resolversOnly"`
}

// PingTarget is a single reachability result.
type PingTarget struct {
	OK    bool   `json:"ok"`
	RTTMs int64  `json:"rttMs"`
	Error string `json:"error"`
}

// PingClone is the per-clone diagnostic row.
type PingClone struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	State         string `json:"state"`
	OK            bool   `json:"ok"`
	RTTMs         int64  `json:"rttMs"`
	Error         string `json:"error"`
	Target        string `json:"target"`
	UptimeMs      int64  `json:"uptimeMs"`
	Resolver      string `json:"resolver"`
	FailureStreak int    `json:"failureStreak"`
	SoftFailures  int    `json:"softFailures"`
	Score         int64  `json:"score"`
	LastError     string `json:"lastError"`
}

// PingResolver is the per-resolver diagnostic row.
type PingResolver struct {
	ID                  string  `json:"id"`
	Name                string  `json:"name"`
	Address             string  `json:"address"`
	Type                string  `json:"type"`
	OK                  bool    `json:"ok"`
	RTTMs               int64   `json:"rttMs"`
	Error               string  `json:"error"`
	State               string  `json:"state"`
	Score               int64   `json:"score"`
	SuccessRate         float64 `json:"successRate"`
	Successes           int64   `json:"successes"`
	Failures            int64   `json:"failures"`
	Timeouts            int64   `json:"timeouts"`
	SoftFailures        int64   `json:"softFailures"`
	ConsecutiveFailures int     `json:"consecutiveFailures"`
	LastProbeMs         int64   `json:"lastProbeMs"`
	LastError           string  `json:"lastError"`
}

// PingReport is the JSON payload returned by Engine.Ping.
type PingReport struct {
	Target     string         `json:"target"`
	Overall    PingTarget     `json:"overall"`
	Clones     []PingClone    `json:"clones"`
	Resolvers  []PingResolver `json:"resolvers"`
	StartedAt  int64          `json:"startedAt"`
	DurationMs int64          `json:"durationMs"`
	Message    string         `json:"message"`
}

// Ping runs a non-disruptive diagnostic against clones and resolvers. It
// never tears down or restarts an active transport.
func (e *Engine) Ping(requestJSON string) string {
	started := time.Now()
	var req PingRequest
	if strings.TrimSpace(requestJSON) != "" {
		if err := json.Unmarshal([]byte(requestJSON), &req); err != nil {
			return mustJSON(PingReport{
				StartedAt: started.UnixMilli(),
				Clones:    []PingClone{},
				Resolvers: []PingResolver{},
				Message:   "invalid ping request: " + err.Error(),
			})
		}
	}
	if req.TimeoutMs <= 0 {
		req.TimeoutMs = 6000
	}
	if req.TimeoutMs > 30000 {
		req.TimeoutMs = 30000
	}
	cfg := e.config()
	if strings.TrimSpace(req.Target) == "" {
		req.Target = cfg.KeepAliveTarget
	}
	if !strings.Contains(req.Target, ":") {
		req.Target += ":443"
	}
	timeout := time.Duration(req.TimeoutMs) * time.Millisecond

	report := PingReport{
		Target:    req.Target,
		StartedAt: started.UnixMilli(),
		Clones:    []PingClone{},
		Resolvers: []PingResolver{},
	}

	clones := e.cloneList()
	if !req.ResolversOnly {
		if req.CloneID != "" {
			filtered := make([]*clone, 0, 1)
			for _, c := range clones {
				if c.cfg.ID == req.CloneID {
					filtered = append(filtered, c)
				}
			}
			clones = filtered
		}

		cloneResults := make([]PingClone, len(clones))
		var wg sync.WaitGroup
		for i, c := range clones {
			wg.Add(1)
			go func(i int, c *clone) {
				defer wg.Done()
				cloneResults[i] = pingClone(c, req.Target, timeout)
			}(i, c)
		}
		wg.Wait()
		report.Clones = cloneResults
	}

	var bestClone *PingClone
	for i := range report.Clones {
		if report.Clones[i].OK && (bestClone == nil || report.Clones[i].RTTMs < bestClone.RTTMs) {
			bestClone = &report.Clones[i]
		}
	}
	if bestClone != nil {
		report.Overall = PingTarget{OK: true, RTTMs: bestClone.RTTMs}
		report.Message = fmt.Sprintf("reachable through %s", bestClone.Name)
	}

	if req.IncludeResolvers || req.ResolversOnly {
		resolvers := uniqueResolvers(e)
		resolverResults := make([]PingResolver, len(resolvers))
		var rwg sync.WaitGroup
		for i, r := range resolvers {
			rwg.Add(1)
			go func(i int, r ResolverConfig) {
				defer rwg.Done()
				resolverResults[i] = pingResolver(e, r, timeout)
			}(i, r)
		}
		rwg.Wait()
		report.Resolvers = resolverResults
	}

	if !report.Overall.OK && len(report.Resolvers) > 0 {
		minRTT := int64(0)
		any := false
		for _, r := range report.Resolvers {
			if r.OK {
				any = true
				if minRTT == 0 || r.RTTMs < minRTT {
					minRTT = r.RTTMs
				}
			}
		}
		if any {
			report.Overall = PingTarget{OK: true, RTTMs: minRTT}
			if req.ResolversOnly {
				report.Message = fmt.Sprintf("re-probed %d resolver(s); fastest %d ms", len(report.Resolvers), minRTT)
			} else {
				report.Message = "resolvers are reachable, but no clone completed the tunnel probe"
			}
		}
	}
	if !report.Overall.OK {
		report.Overall = PingTarget{OK: false, Error: "all probes failed"}
		if report.Message == "" {
			report.Message = "no clone or resolver responded"
		}
	}

	report.DurationMs = time.Since(started).Milliseconds()
	e.logs.infof("ping", "diagnostics finished in %dms: %s", report.DurationMs, report.Message)
	return mustJSON(report)
}

func pingClone(c *clone, target string, timeout time.Duration) PingClone {
	out := PingClone{
		ID:     c.cfg.ID,
		Name:   c.cfg.Name,
		State:  string(c.stateNow()),
		Target: target,
	}
	c.mu.RLock()
	if !c.startedAt.IsZero() {
		out.UptimeMs = time.Since(c.startedAt).Milliseconds()
	}
	if c.sess != nil {
		out.Resolver = c.sess.resolver
	}
	out.FailureStreak = c.failures
	if out.FailureStreak == 0 {
		out.FailureStreak = c.softFailures
	}
	out.SoftFailures = c.softFailures
	out.LastError = c.lastErr
	c.mu.RUnlock()
	out.Score = c.adaptiveScore() / 10

	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	start := time.Now()
	conn, err := c.dialRawTimeout(ctx, target, timeout)
	if err != nil {
		out.Error = err.Error()
		return out
	}
	_ = conn.Close()
	out.OK = true
	out.RTTMs = time.Since(start).Milliseconds()
	return out
}

func uniqueResolvers(e *Engine) []ResolverConfig {
	cfg := e.config()
	seen := map[string]bool{}
	out := []ResolverConfig{}
	for _, c := range cfg.Clones {
		for _, r := range c.Resolvers {
			if seen[r.Address] {
				continue
			}
			seen[r.Address] = true
			out = append(out, r)
		}
	}
	return out
}

// pingResolver performs a read-only diagnostic probe. It must not record
// failures or successes into the resolver pool, because an operator-triggered
// timeout is not proof that the resolver is unhealthy for active tunnels.
func pingResolver(e *Engine, r ResolverConfig, timeout time.Duration) PingResolver {
	out := PingResolver{ID: r.ID, Name: r.Name, Address: r.Address, Type: r.Type}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	start := time.Now()
	err := resolverProbe(ctx, e, r, timeout)
	if err != nil {
		out.Error = err.Error()
		fillPingResolver(e, r, &out)
		return out
	}
	out.OK = true
	out.RTTMs = time.Since(start).Milliseconds()
	fillPingResolver(e, r, &out)
	return out
}

func fillPingResolver(e *Engine, r ResolverConfig, out *PingResolver) {
	if e == nil || e.resolvers == nil {
		return
	}
	snap := e.resolvers.snapshotFor(r)
	out.State = snap.State
	out.Score = snap.Score
	out.SuccessRate = snap.SuccessRate
	out.Successes = snap.Successes
	out.Failures = snap.Failures
	out.Timeouts = snap.Timeouts
	out.SoftFailures = snap.SoftFailures
	out.ConsecutiveFailures = snap.ConsecutiveFailures
	out.LastProbeMs = snap.LastProbeMs
	out.LastError = snap.LastError
}

func resolverProbe(ctx context.Context, e *Engine, r ResolverConfig, timeout time.Duration) error {
	switch strings.ToLower(r.Type) {
	case "doh":
		host, err := dohHost(r.Address)
		if err != nil {
			return err
		}
		return tlsReachability(ctx, e, net.JoinHostPort(host, "443"), host, timeout)
	case "dot":
		host := r.Address
		serverName := host
		if h, _, err := net.SplitHostPort(host); err == nil {
			serverName = h
		}
		return tlsReachability(ctx, e, host, serverName, timeout)
	default:
		return dnsExchange(ctx, e, "udp", r.Address, timeout)
	}
}

func tlsReachability(ctx context.Context, e *Engine, address, serverName string, timeout time.Duration) error {
	dialer := &net.Dialer{Timeout: timeout, Control: e.control}
	tlsDialer := &tls.Dialer{
		NetDialer: dialer,
		Config:    &tls.Config{InsecureSkipVerify: true, ServerName: serverName},
	}
	conn, err := tlsDialer.DialContext(ctx, "tcp", address)
	if err != nil {
		return err
	}
	return conn.Close()
}

func dohHost(raw string) (string, error) {
	if !strings.Contains(raw, "://") {
		raw = "https://" + raw
	}
	u, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	if u.Hostname() == "" {
		return "", errors.New("doh url has no host")
	}
	return u.Hostname(), nil
}

func dnsExchange(ctx context.Context, e *Engine, network, address string, timeout time.Duration) error {
	dialer := &net.Dialer{Timeout: timeout, Control: e.control}
	conn, err := dialer.DialContext(ctx, network, address)
	if err != nil {
		return err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(timeout))
	if _, err := conn.Write(buildDNSProbeQuery()); err != nil {
		return err
	}
	buf := make([]byte, 1024)
	_, err = conn.Read(buf)
	return err
}

// buildDNSProbeQuery builds a minimal A query for example.com. Any valid DNS
// answer proves resolver reachability; the content is irrelevant.
func buildDNSProbeQuery() []byte {
	id := uint16(time.Now().UnixNano() & 0xffff)
	buf := make([]byte, 0, 32)
	buf = append(buf, byte(id>>8), byte(id), 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
	for _, label := range strings.Split("example.com", ".") {
		buf = append(buf, byte(len(label)))
		buf = append(buf, label...)
	}
	buf = append(buf, 0x00, 0x00, 0x01, 0x00, 0x01)
	return buf
}
