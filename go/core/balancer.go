package core

import (
	"fmt"
	"math"
	"math/rand"
	"sort"
	"time"
)

// Balancer tuning knobs that are not worth exposing as settings.
const (
	// minHealthyPool is the number of healthy clones below which degraded
	// clones are admitted to the candidate set (with a reduced share) so one
	// healthy clone does not absorb every new connection during a partial outage.
	minHealthyPool = 2

	// rampDuration is how long a freshly recovered clone takes to reach a full
	// share of traffic ("slow start").
	rampDuration = 30 * time.Second

	// degradedShare scales the traffic share of a degraded clone.
	degradedShare = 0.4

	// degradedLatencyPenalty is added (ms) to the latency score of a degraded clone.
	degradedLatencyPenalty = 1000

	// latencyStaleAfter / latencyDecayOver control how an old RTT sample drifts
	// back towards the "unmeasured" default instead of being trusted forever.
	latencyStaleAfter = 120 * time.Second
	latencyDecayOver  = 300 * time.Second
	unmeasuredLatency = 500

	// failoverTierSaturation is the in-flight load at which a failover tier is
	// considered saturated and traffic spills into the next priority tier.
	failoverTierSaturation = 48

	maxSkipReasons = 12
)

// Capacity-aware scoring (Config.CapacityAwareBalancing). Throughput numbers are
// bytes per second of tunnel traffic (tx+rx) observed on one clone.
const (
	// capacityHalfLife is how fast a clone's remembered peak throughput fades,
	// so a clone that got slower stops being preferred after a while.
	capacityHalfLife = 5 * time.Minute

	// capacityBonusMax is the largest score reduction (ms) for a high-capacity
	// clone. The bonus follows peak/(peak+capacityHalfSat), so it keeps
	// separating 30 KB/s from 150 KB/s clones instead of saturating at 30 KB/s.
	capacityBonusMax = 1500.0
	capacityHalfSat  = 64.0 * 1024

	// utilizationPenaltyMax is the largest score increase (ms) for a clone that
	// is currently running at its observed peak, so a new connection prefers a
	// clone with spare headroom over one saturated by a big transfer.
	utilizationPenaltyMax = 600.0

	// minCapacityForUtil avoids penalising clones whose peak is just idle noise.
	minCapacityForUtil = 8.0 * 1024
)

// capacityAdjustment returns the score delta (ms, negative is better) for a
// clone with the given observed peak and current throughput.
func capacityAdjustment(peak, current float64) float64 {
	if peak <= 0 {
		return 0
	}
	adj := -capacityBonusMax * peak / (peak + capacityHalfSat)
	if peak >= minCapacityForUtil {
		util := current / peak
		if util < 0 {
			util = 0
		}
		if util > 1 {
			util = 1
		}
		adj += utilizationPenaltyMax * util * util
	}
	return adj
}

// Balancer profiles tune how strongly failures influence the adaptive score.
const (
	BalancerBalanced = "balanced"
	BalancerStable   = "stable"
	BalancerUnstable = "unstable"
)

func normalizeBalancerProfile(s string) string {
	switch s {
	case BalancerStable, "stable_network":
		return BalancerStable
	case BalancerUnstable, "unstable_network":
		return BalancerUnstable
	default:
		return BalancerBalanced
	}
}

// balancerTuning holds the adaptive-score weights for one profile.
type balancerTuning struct {
	loadPenalty     float64 // ms per in-flight connection
	failurePenalty  float64 // ms per unit of failure pressure
	degradedPenalty float64 // ms added while the clone is degraded
	rampPenalty     float64 // ms added right after recovery, fading to zero
	failHalfLife    time.Duration
	capacityAware   bool // use peak throughput and utilisation (Config.CapacityAwareBalancing)
}

func tuningFor(profile string) balancerTuning {
	switch normalizeBalancerProfile(profile) {
	case BalancerStable:
		return balancerTuning{loadPenalty: 150, failurePenalty: 900, degradedPenalty: 800, rampPenalty: 250, failHalfLife: 30 * time.Second}
	case BalancerUnstable:
		return balancerTuning{loadPenalty: 200, failurePenalty: 3000, degradedPenalty: 2500, rampPenalty: 700, failHalfLife: 120 * time.Second}
	default:
		return balancerTuning{loadPenalty: 180, failurePenalty: 1800, degradedPenalty: 1500, rampPenalty: 400, failHalfLife: 60 * time.Second}
	}
}

// tuning returns the profile configured on the owning engine (balanced when
// the clone is not attached to one, e.g. in unit tests).
func (c *clone) tuning() balancerTuning {
	if c.engine == nil {
		return tuningFor(BalancerBalanced)
	}
	cfg := c.engine.config()
	t := tuningFor(cfg.BalancerProfile)
	t.capacityAware = cfg.CapacityAwareBalancing
	return t
}

func decayFactor(elapsed, halfLife time.Duration) float64 {
	if elapsed <= 0 || halfLife <= 0 {
		return 1
	}
	return math.Pow(0.5, elapsed.Seconds()/halfLife.Seconds())
}

// addPressureLocked records a failure event. The caller must hold c.mu.
// A hard failure counts 1.0 and a soft failure 0.5, so balanced mode matches
// the earlier 1800 / 900 ms penalties, but the value now decays over time
// instead of dominating the score until the next hard reset.
func (c *clone) addPressureLocked(weight float64, now time.Time, halfLife time.Duration) {
	if !c.failPressureAt.IsZero() {
		c.failPressure *= decayFactor(now.Sub(c.failPressureAt), halfLife)
	}
	c.failPressure += weight
	if c.failPressure > 6 {
		c.failPressure = 6
	}
	c.failPressureAt = now
}

// decayPressureOnSuccessLocked halves-ish the pressure at most once per
// second while real traffic keeps succeeding. The caller must hold c.mu.
func (c *clone) decayPressureOnSuccessLocked(now time.Time) {
	if c.failPressure <= 0 {
		return
	}
	if now.Sub(c.pressureDecayAt) < time.Second {
		return
	}
	c.failPressure *= 0.7
	c.pressureDecayAt = now
	if c.failPressure < 0.01 {
		c.failPressure = 0
	}
}

// failurePressureAt returns the time-decayed failure pressure.
func (c *clone) failurePressureAt(now time.Time, halfLife time.Duration) float64 {
	c.mu.RLock()
	p, at := c.failPressure, c.failPressureAt
	c.mu.RUnlock()
	if p <= 0 || at.IsZero() {
		return 0
	}
	return p * decayFactor(now.Sub(at), halfLife)
}

// effectiveLatency trusts a fresh RTT sample, and lets an old one drift back
// towards the unmeasured default so ancient measurements stop steering traffic.
func effectiveLatency(latency int64, sampledAt, now time.Time) float64 {
	if latency <= 0 {
		return unmeasuredLatency
	}
	if sampledAt.IsZero() {
		return float64(latency)
	}
	age := now.Sub(sampledAt)
	if age <= latencyStaleAfter {
		return float64(latency)
	}
	frac := float64(age-latencyStaleAfter) / float64(latencyDecayOver)
	if frac > 1 {
		frac = 1
	}
	return float64(latency) + (unmeasuredLatency-float64(latency))*frac
}

// rampFactor is 1.0 for a settled clone and climbs from 0.25 to 1.0 over
// rampDuration after the clone (re)gained healthy status.
func (c *clone) rampFactor(now time.Time) float64 {
	c.mu.RLock()
	rec := c.recoveredAt
	c.mu.RUnlock()
	if rec.IsZero() {
		return 1
	}
	age := now.Sub(rec)
	if age >= rampDuration {
		return 1
	}
	if age < 0 {
		age = 0
	}
	return 0.25 + 0.75*float64(age)/float64(rampDuration)
}

// shareFactor scales a clone's traffic share: slow start after recovery and a
// reduced share while degraded.
func (c *clone) shareFactor(now time.Time) float64 {
	f := c.rampFactor(now)
	c.mu.RLock()
	degraded := c.state == StateDegraded
	c.mu.RUnlock()
	if degraded {
		f *= degradedShare
	}
	return f
}

// effectiveWeight is the integer weight used by smooth weighted round-robin.
func (c *clone) effectiveWeight(now time.Time) int64 {
	w := c.cfg.Weight
	if w < 1 {
		w = 1
	}
	eff := int64(math.Round(float64(w) * 100 * c.shareFactor(now)))
	if eff < 1 {
		eff = 1
	}
	return eff
}

type eligibility int

const (
	eligibleHealthy eligibility = iota
	eligibleDegraded
	ineligible
)

// eligibility classifies the clone for routing and explains why it is skipped.
func (c *clone) eligibility(exclude map[string]bool) (eligibility, string) {
	if exclude != nil && exclude[c.cfg.ID] {
		return ineligible, "already tried for this connection"
	}
	c.mu.RLock()
	defer c.mu.RUnlock()
	if !c.cfg.Enabled {
		return ineligible, "disabled"
	}
	switch c.state {
	case StateHealthy:
		if c.sess == nil {
			return ineligible, "no transport session"
		}
		return eligibleHealthy, ""
	case StateDegraded:
		if c.sess == nil {
			return ineligible, "no transport session"
		}
		return eligibleDegraded, ""
	default:
		return ineligible, string(c.state)
	}
}

// BalancerSkip explains why one clone was not a routing candidate.
type BalancerSkip struct {
	Name   string `json:"name"`
	Reason string `json:"reason"`
}

// BalancerSnapshot is the last routing decision, exposed for diagnostics.
type BalancerSnapshot struct {
	Strategy   string         `json:"strategy"`
	Profile    string         `json:"profile"`
	Healthy    int            `json:"healthy"`
	Degraded   int            `json:"degraded"`
	Candidates int            `json:"candidates"`
	Picked     string         `json:"picked"`
	Reason     string         `json:"reason"`
	PickedAtMs int64          `json:"pickedAtMs"`
	Skipped    []BalancerSkip `json:"skipped"`
}

type balancerPools struct {
	healthy    []*clone
	degraded   []*clone
	candidates []*clone
	skipped    []BalancerSkip
}

// classifyClones splits clones into the healthy and degraded pools and builds
// the candidate set: healthy clones always, degraded clones as a penalised
// fallback when fewer than minHealthyPool healthy clones remain.
func classifyClones(clones []*clone, exclude map[string]bool) balancerPools {
	var p balancerPools
	for _, c := range clones {
		class, why := c.eligibility(exclude)
		switch class {
		case eligibleHealthy:
			p.healthy = append(p.healthy, c)
		case eligibleDegraded:
			p.degraded = append(p.degraded, c)
		default:
			if len(p.skipped) < maxSkipReasons {
				p.skipped = append(p.skipped, BalancerSkip{Name: c.cfg.Name, Reason: why})
			}
		}
	}
	switch {
	case len(p.healthy) == 0:
		p.candidates = p.degraded
	case len(p.healthy) < minHealthyPool && len(p.degraded) > 0:
		p.candidates = make([]*clone, 0, len(p.healthy)+len(p.degraded))
		p.candidates = append(p.candidates, p.healthy...)
		p.candidates = append(p.candidates, p.degraded...)
	default:
		p.candidates = p.healthy
	}
	return p
}

// pickClone chooses a clone according to the configured strategy. `exclude`
// holds clone ids already attempted for the current connection.
func (e *Engine) pickClone(exclude map[string]bool) *clone {
	e.mu.Lock()
	clones := e.cloneSliceLocked()
	e.mu.Unlock()
	return e.pickCloneFrom(clones, exclude)
}

// pickCloneFrom uses the configured strategy over a caller-filtered clone
// pool. UDP uses this to exclude transports that have not demonstrated a
// working UDPGW path without changing ordinary TCP selection.
func (e *Engine) pickCloneFrom(clones []*clone, exclude map[string]bool) *clone {
	e.mu.Lock()
	strategy := e.cfg.Strategy
	profile := e.cfg.BalancerProfile
	capacityAware := e.cfg.CapacityAwareBalancing
	e.mu.Unlock()

	if len(clones) == 0 {
		return nil
	}
	pools := classifyClones(clones, exclude)
	if len(pools.candidates) == 0 {
		e.noteDecision(strategy, profile, pools, nil, "no usable clone")
		return nil
	}
	tuning := tuningFor(profile)
	tuning.capacityAware = capacityAware
	picked, reason := e.choose(strategy, tuning, pools.candidates)
	e.noteDecision(strategy, profile, pools, picked, reason)
	return picked
}

func (e *Engine) choose(strategy string, t balancerTuning, candidates []*clone) (*clone, string) {
	now := time.Now()
	switch strategy {
	case StrategyLeastConn:
		best := candidates[0]
		for _, c := range candidates[1:] {
			if c.activeLoad() < best.activeLoad() {
				best = c
			}
		}
		return best, fmt.Sprintf("fewest in-flight connections (%d)", best.activeLoad())
	case StrategyWeightedLeastConn:
		var best *clone
		bestRatio := 0.0
		for _, c := range candidates {
			w := float64(c.cfg.Weight)
			if w < 1 {
				w = 1
			}
			ratio := float64(c.activeLoad()+1) / (w * c.shareFactor(now))
			if best == nil || ratio < bestRatio || (ratio == bestRatio && c.latencyScore() < best.latencyScore()) {
				best, bestRatio = c, ratio
			}
		}
		return best, fmt.Sprintf("lowest load per weight (%.1f)", bestRatio)
	case StrategyLatency:
		best := candidates[0]
		bestScore := best.latencyScore()
		for _, c := range candidates[1:] {
			if score := c.latencyScore(); score < bestScore {
				best, bestScore = c, score
			}
		}
		return best, fmt.Sprintf("lowest recent RTT score (%d ms)", bestScore)
	case StrategyFailover:
		return pickFailover(candidates)
	case StrategyAdaptive:
		best := candidates[0]
		bestScore := best.adaptiveScoreWith(t)
		for _, c := range candidates[1:] {
			if score := c.adaptiveScoreWith(t); score < bestScore {
				best, bestScore = c, score
			}
		}
		return best, fmt.Sprintf("best adaptive score (%d)", bestScore/10)
	case StrategyP2C:
		if len(candidates) == 1 {
			return candidates[0], "only candidate"
		}
		i := rand.Intn(len(candidates))
		j := rand.Intn(len(candidates) - 1)
		if j >= i {
			j++
		}
		a, b := candidates[i], candidates[j]
		sa, sb := a.adaptiveScoreWith(t), b.adaptiveScoreWith(t)
		if sb < sa {
			return b, fmt.Sprintf("won power-of-two sample (score %d vs %d)", sb/10, sa/10)
		}
		return a, fmt.Sprintf("won power-of-two sample (score %d vs %d)", sa/10, sb/10)
	default:
		return e.pickSmoothWRR(candidates, now)
	}
}

// pickSmoothWRR is nginx-style smooth weighted round-robin: every candidate
// gains its weight in credit, the richest one is picked and pays the total.
// Unlike a repeated ring it has no weight cap and interleaves evenly.
func (e *Engine) pickSmoothWRR(candidates []*clone, now time.Time) (*clone, string) {
	e.wrrMu.Lock()
	defer e.wrrMu.Unlock()
	var total int64
	var best *clone
	for _, c := range candidates {
		w := c.effectiveWeight(now)
		c.wrrCredit += w
		total += w
		if best == nil || c.wrrCredit > best.wrrCredit {
			best = c
		}
	}
	best.wrrCredit -= total
	return best, fmt.Sprintf("smooth weighted round-robin (weight %d)", best.cfg.Weight)
}

// pickFailover treats priority as a tier. The lowest tier with an unsaturated
// clone wins; inside a tier the lowest latency+load score is used. A saturated
// or fully unavailable tier falls through to the next one automatically.
func pickFailover(candidates []*clone) (*clone, string) {
	sorted := make([]*clone, len(candidates))
	copy(sorted, candidates)
	sort.SliceStable(sorted, func(i, j int) bool { return sorted[i].priority() < sorted[j].priority() })

	for start := 0; start < len(sorted); {
		tier := sorted[start].priority()
		end := start
		for end < len(sorted) && sorted[end].priority() == tier {
			end++
		}
		var best *clone
		var bestScore int64
		for _, c := range sorted[start:end] {
			if c.activeLoad() >= failoverTierSaturation {
				continue
			}
			if score := c.latencyScore(); best == nil || score < bestScore {
				best, bestScore = c, score
			}
		}
		if best != nil {
			return best, fmt.Sprintf("priority tier %d (score %d)", tier, bestScore)
		}
		start = end
	}
	// Every tier is saturated: use the least loaded clone overall.
	best := sorted[0]
	for _, c := range sorted[1:] {
		if c.activeLoad() < best.activeLoad() {
			best = c
		}
	}
	return best, "all tiers saturated; least loaded clone"
}

func (e *Engine) noteDecision(strategy, profile string, pools balancerPools, picked *clone, reason string) {
	d := BalancerSnapshot{
		Strategy:   strategy,
		Profile:    normalizeBalancerProfile(profile),
		Healthy:    len(pools.healthy),
		Degraded:   len(pools.degraded),
		Candidates: len(pools.candidates),
		Reason:     reason,
		PickedAtMs: time.Now().UnixMilli(),
		Skipped:    pools.skipped,
	}
	if picked != nil {
		d.Picked = picked.cfg.Name
	}
	e.balMu.Lock()
	e.lastDecision = d
	e.balMu.Unlock()
}

func (e *Engine) balancerSnapshot(cfg Config) BalancerSnapshot {
	e.balMu.Lock()
	d := e.lastDecision
	e.balMu.Unlock()
	d.Strategy = cfg.Strategy
	d.Profile = normalizeBalancerProfile(cfg.BalancerProfile)
	if d.Skipped == nil {
		d.Skipped = []BalancerSkip{}
	}
	return d
}
