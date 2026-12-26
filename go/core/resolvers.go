package core

import (
	"context"
	"errors"
	"math"
	"net"
	"sort"
	"strings"
	"sync"
	"time"
)

type resolverStats struct {
	cfg ResolverConfig

	rttMs               float64
	hasRTT              bool
	successes           int64
	failures            int64
	timeouts            int64
	softFailures        int64
	consecutiveFailures int
	probes              int64

	lastError     string
	lastProbe     time.Time
	lastSuccess   time.Time
	lastFailure   time.Time
	cooldownUntil time.Time

	active    int
	preferred int
}

// resolverPool keeps continuous per-resolver health scores shared by every
// clone. It is the source of truth for resolver spread, cooldowns and
// background probing of fallback resolvers.
type resolverPool struct {
	eng *Engine

	mu        sync.Mutex
	stats     map[string]*resolverStats
	order     []string
	lastNudge map[string]time.Time
}

func newResolverPool(e *Engine) *resolverPool {
	return &resolverPool{
		eng:       e,
		stats:     map[string]*resolverStats{},
		lastNudge: map[string]time.Time{},
	}
}

func resolverKey(r ResolverConfig) string {
	return strings.ToLower(strings.TrimSpace(r.Type)) + "|" + strings.TrimSpace(r.Address)
}

func (p *resolverPool) syncConfig(cfg Config) {
	p.mu.Lock()
	defer p.mu.Unlock()
	next := make(map[string]*resolverStats, len(p.stats))
	order := make([]string, 0, len(p.stats))
	for _, clone := range cfg.Clones {
		for i, r := range clone.Resolvers {
			key := resolverKey(r)
			st := next[key]
			if st == nil {
				if old := p.stats[key]; old != nil {
					st = old
				} else {
					st = &resolverStats{}
				}
				st.cfg = r
				st.preferred = 0
				next[key] = st
				order = append(order, key)
			}
			if i == 0 && clone.Enabled {
				st.preferred++
			}
		}
	}
	p.stats = next
	p.order = order
}

func (p *resolverPool) setActive(key string, delta int) {
	p.mu.Lock()
	if st := p.stats[key]; st != nil {
		st.active += delta
		if st.active < 0 {
			st.active = 0
		}
	}
	p.mu.Unlock()
}

func (p *resolverPool) recordSuccess(key string, rtt time.Duration) {
	now := time.Now()
	ms := 0.0
	if rtt > 0 {
		ms = float64(rtt.Microseconds()) / 1000.0
		if ms < 1 {
			ms = 1
		}
		if ms > 60000 {
			ms = 60000
		}
	}
	p.mu.Lock()
	st := p.stats[key]
	if st == nil {
		p.mu.Unlock()
		return
	}
	if rtt > 0 {
		if !st.hasRTT {
			st.rttMs = ms
			st.hasRTT = true
		} else {
			st.rttMs = st.rttMs*0.7 + ms*0.3
		}
	}
	st.successes++
	st.consecutiveFailures = 0
	st.softFailures = 0
	st.lastError = ""
	st.lastSuccess = now
	st.cooldownUntil = time.Time{}
	p.mu.Unlock()
}

func (p *resolverPool) recordFailure(key string, err error, timeout bool) {
	if err == nil {
		return
	}
	now := time.Now()
	p.mu.Lock()
	st := p.stats[key]
	if st == nil {
		p.mu.Unlock()
		return
	}
	st.failures++
	if timeout {
		st.timeouts++
	}
	st.consecutiveFailures++
	st.lastError = err.Error()
	st.lastFailure = now
	// A single failed probe is common during a network transition, sleep/resume
	// or TUN route change. Resolver health is only reported as degraded after
	// two consecutive failures; one failure still lowers the selection score so
	// new sessions prefer other resolvers.
	if st.consecutiveFailures >= 2 {
		cd := 15 * time.Second
		if timeout {
			cd = 20 * time.Second
		}
		if extra := time.Duration(st.consecutiveFailures-2) * 10 * time.Second; extra > 0 {
			cd += extra
		}
		if cd > 90*time.Second {
			cd = 90 * time.Second
		}
		st.cooldownUntil = now.Add(cd)
	}
	p.mu.Unlock()
}

func (p *resolverPool) recordSoftFailure(key string, err error) {
	if err == nil {
		return
	}
	now := time.Now()
	p.mu.Lock()
	st := p.stats[key]
	if st == nil {
		p.mu.Unlock()
		return
	}
	st.softFailures++
	st.lastError = err.Error()
	st.lastFailure = now
	if st.softFailures >= 3 {
		st.cooldownUntil = now.Add(12 * time.Second)
	}
	p.mu.Unlock()
}

func (p *resolverPool) recordProbe(key string, rtt time.Duration, err error, timeout bool) {
	now := time.Now()
	p.mu.Lock()
	if st := p.stats[key]; st != nil {
		st.lastProbe = now
		st.probes++
	}
	p.mu.Unlock()
	if err != nil {
		p.recordFailure(key, err, timeout)
		return
	}
	p.recordSuccess(key, rtt)
}

func (p *resolverPool) scoreLocked(st *resolverStats, now time.Time) float64 {
	score := 350.0
	if st.hasRTT {
		score = st.rttMs
	}
	samples := st.successes + st.failures
	if samples > 0 {
		failRate := float64(st.failures) / float64(samples)
		score += failRate * 900.0
	}
	score += float64(st.consecutiveFailures) * 1000.0
	timeouts := st.timeouts
	if timeouts > 8 {
		timeouts = 8
	}
	score += float64(timeouts) * 120.0
	score += float64(st.softFailures) * 250.0
	if now.Before(st.cooldownUntil) {
		remaining := st.cooldownUntil.Sub(now).Seconds()
		score += 4000.0 + remaining*80.0
	}
	return score
}

func (p *resolverPool) stateLocked(st *resolverStats, now time.Time) string {
	if st == nil {
		return "unknown"
	}
	samples := st.successes + st.failures
	if samples == 0 && st.probes == 0 && !st.hasRTT {
		return "unknown"
	}
	if st.consecutiveFailures >= 3 || (st.failures >= 3 && st.successes == 0) {
		return "unavailable"
	}
	if now.Before(st.cooldownUntil) ||
		st.consecutiveFailures >= 2 ||
		st.softFailures >= 2 ||
		(samples >= 4 && float64(st.failures)/float64(samples) > 0.35 && st.successes < 3) {
		return "degraded"
	}
	return "healthy"
}

func (p *resolverPool) hasDegraded() bool {
	if p == nil {
		return false
	}
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, st := range p.stats {
		if st == nil {
			continue
		}
		if st.consecutiveFailures > 0 || st.softFailures > 0 || now.Before(st.cooldownUntil) {
			return true
		}
	}
	return false
}

func (p *resolverPool) allowNudge(cloneID string, window time.Duration) bool {
	if p == nil || cloneID == "" {
		return false
	}
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.lastNudge == nil {
		p.lastNudge = map[string]time.Time{}
	}
	if last, ok := p.lastNudge[cloneID]; ok && now.Sub(last) < window {
		return false
	}
	p.lastNudge[cloneID] = now
	return true
}

func (p *resolverPool) snapshotLocked(st *resolverStats, now time.Time) ResolverSnapshot {
	samples := st.successes + st.failures
	successRate := 0.0
	if samples > 0 {
		successRate = float64(st.successes) / float64(samples)
	}
	rttMs := int64(0)
	if st.hasRTT {
		rttMs = int64(st.rttMs + 0.5)
	}
	lastProbeMs := int64(0)
	if !st.lastProbe.IsZero() {
		lastProbeMs = st.lastProbe.UnixMilli()
	}
	return ResolverSnapshot{
		ID:                  st.cfg.ID,
		Name:                st.cfg.Name,
		Address:             st.cfg.Address,
		Type:                st.cfg.Type,
		State:               p.stateLocked(st, now),
		RTTMs:               rttMs,
		Score:               int64(p.scoreLocked(st, now) + 0.5),
		SuccessRate:         successRate,
		Successes:           st.successes,
		Failures:            st.failures,
		Timeouts:            st.timeouts,
		SoftFailures:        st.softFailures,
		ConsecutiveFailures: st.consecutiveFailures,
		Probes:              st.probes,
		ActiveClones:        st.active,
		PreferredClones:     st.preferred,
		LastError:           st.lastError,
		LastProbeMs:         lastProbeMs,
	}
}

func (p *resolverPool) snapshot() []ResolverSnapshot {
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	out := make([]ResolverSnapshot, 0, len(p.order))
	for _, key := range p.order {
		st := p.stats[key]
		if st == nil {
			continue
		}
		out = append(out, p.snapshotLocked(st, now))
	}
	return out
}

func (p *resolverPool) snapshotFor(r ResolverConfig) ResolverSnapshot {
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	st := p.stats[resolverKey(r)]
	if st == nil {
		return ResolverSnapshot{
			ID:      r.ID,
			Name:    r.Name,
			Address: r.Address,
			Type:    r.Type,
			State:   "unknown",
		}
	}
	return p.snapshotLocked(st, now)
}

func (p *resolverPool) health(r ResolverConfig) (string, int64) {
	if p == nil || strings.TrimSpace(r.Address) == "" {
		return "", 0
	}
	snap := p.snapshotFor(r)
	return snap.State, snap.Score
}

func resolverJitter(cloneID string, index int) float64 {
	var h uint32 = 2166136261
	for i := 0; i < len(cloneID); i++ {
		h ^= uint32(cloneID[i])
		h *= 16777619
	}
	h ^= uint32(index) * 2654435761
	return float64(h%997) / 100.0 // 0..9.96 ms deterministic tie-breaker
}

func (p *resolverPool) choose(cfg CloneConfig, cloneID string) *ResolverConfig {
	if len(cfg.Resolvers) == 0 {
		return nil
	}
	if len(cfg.Resolvers) == 1 {
		r := cfg.Resolvers[0]
		return &r
	}
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	bestIndex := 0
	bestScore := math.MaxFloat64
	for i, r := range cfg.Resolvers {
		key := resolverKey(r)
		score := 350.0
		if st := p.stats[key]; st != nil {
			score = p.scoreLocked(st, now)
			otherPreferred := st.preferred
			if i == 0 && otherPreferred > 0 {
				otherPreferred-- // this clone itself is included in preferred counts
			}
			usage := st.active + otherPreferred
			if usage < 0 {
				usage = 0
			}
			score += float64(usage) * 115.0
		}
		if i == 0 {
			score -= 20.0
		}
		score += resolverJitter(cloneID, i)
		if score < bestScore {
			bestScore = score
			bestIndex = i
		}
	}
	r := cfg.Resolvers[bestIndex]
	return &r
}

func (p *resolverPool) quickChoose(ctx context.Context, e *Engine, c *clone) *ResolverConfig {
	if len(c.cfg.Resolvers) < 2 || ctx == nil || e == nil {
		return p.choose(c.cfg, c.cfg.ID)
	}
	now := time.Now()
	jobs := make([]ResolverConfig, 0, 3)
	p.mu.Lock()
	for i, r := range c.cfg.Resolvers {
		if i >= 3 {
			break
		}
		st := p.stats[resolverKey(r)]
		stale := st == nil || (!st.hasRTT && st.successes+st.failures == 0) ||
			now.Sub(st.lastProbe) > 15*time.Second || now.Before(st.cooldownUntil)
		if stale {
			jobs = append(jobs, r)
		}
	}
	p.mu.Unlock()
	if len(jobs) == 0 {
		return p.choose(c.cfg, c.cfg.ID)
	}
	const timeout = 1800 * time.Millisecond
	var wg sync.WaitGroup
	for _, r := range jobs {
		wg.Add(1)
		go func(r ResolverConfig) {
			defer wg.Done()
			probeCtx, cancel := context.WithTimeout(ctx, timeout)
			defer cancel()
			start := time.Now()
			err := resolverProbe(probeCtx, e, r, timeout)
			key := resolverKey(r)
			if err != nil {
				if errors.Is(ctx.Err(), context.Canceled) {
					return
				}
				p.recordProbe(key, 0, err, isTimeoutError(err, probeCtx))
				return
			}
			p.recordProbe(key, time.Since(start), nil, false)
		}(r)
	}
	wg.Wait()
	return p.choose(c.cfg, c.cfg.ID)
}

func (p *resolverPool) startProbeLoop(ctx context.Context) {
	go func() {
		timer := time.NewTimer(2 * time.Second)
		defer timer.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-timer.C:
				p.probeDue(ctx, 4)
				interval := 20 * time.Second
				if p.hasDegraded() {
					interval = 5 * time.Second
				}
				timer.Reset(interval)
			}
		}
	}()
}

func (p *resolverPool) probeDue(ctx context.Context, limit int) {
	if p == nil || p.eng == nil || ctx == nil || limit <= 0 {
		return
	}
	now := time.Now()
	minGap := 5 * time.Second
	if p.hasDegraded() {
		minGap = 3 * time.Second
	}
	type candidate struct {
		r    ResolverConfig
		rank int
		last time.Time
	}
	p.mu.Lock()
	cands := make([]candidate, 0, len(p.order))
	for _, key := range p.order {
		st := p.stats[key]
		if st == nil {
			continue
		}
		if !st.lastProbe.IsZero() && now.Sub(st.lastProbe) < minGap {
			continue
		}
		state := p.stateLocked(st, now)
		rank := 0
		switch state {
		case "unavailable":
			rank = 3
		case "degraded":
			rank = 2
		default:
			if st.preferred == 0 {
				rank = 1
			}
		}
		cands = append(cands, candidate{r: st.cfg, rank: rank, last: st.lastProbe})
	}
	sort.SliceStable(cands, func(i, j int) bool {
		if cands[i].rank != cands[j].rank {
			return cands[i].rank > cands[j].rank
		}
		return cands[i].last.Before(cands[j].last)
	})
	jobs := make([]ResolverConfig, 0, limit)
	for i := 0; i < len(cands) && i < limit; i++ {
		jobs = append(jobs, cands[i].r)
		if st := p.stats[resolverKey(cands[i].r)]; st != nil {
			st.lastProbe = now // reserve so overlapping ticks cannot duplicate work
		}
	}
	p.mu.Unlock()
	if len(jobs) == 0 {
		return
	}
	const timeout = 4 * time.Second
	var wg sync.WaitGroup
	for _, r := range jobs {
		wg.Add(1)
		go func(r ResolverConfig) {
			defer wg.Done()
			probeCtx, cancel := context.WithTimeout(ctx, timeout)
			defer cancel()
			start := time.Now()
			err := resolverProbe(probeCtx, p.eng, r, timeout)
			key := resolverKey(r)
			if err != nil {
				if ctx.Err() != nil {
					return
				}
				p.recordProbe(key, 0, err, isTimeoutError(err, probeCtx))
				if p.eng != nil {
					p.eng.onResolverProbed(r, false)
				}
				return
			}
			p.recordProbe(key, time.Since(start), nil, false)
			if p.eng != nil {
				p.eng.onResolverProbed(r, true)
			}
		}(r)
	}
	wg.Wait()
}

func isTimeoutError(err error, ctx context.Context) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	if ctx != nil && errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return true
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "timeout") ||
		strings.Contains(msg, "deadline exceeded") ||
		strings.Contains(msg, "timed out")
}
