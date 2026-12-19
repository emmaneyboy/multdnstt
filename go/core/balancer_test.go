package core

import (
	"testing"
	"time"
)

func testClone(id string, weight, priority int, state HealthState) *clone {
	return &clone{
		cfg:   CloneConfig{ID: id, Name: id, Weight: weight, Priority: priority, Enabled: true},
		state: state,
		sess:  &cloneSession{},
	}
}

func TestSmoothWRRFollowsWeights(t *testing.T) {
	e := &Engine{}
	a := testClone("a", 3, 10, StateHealthy)
	b := testClone("b", 1, 10, StateHealthy)
	counts := map[string]int{}
	for i := 0; i < 400; i++ {
		picked, _ := e.pickSmoothWRR([]*clone{a, b}, time.Now())
		counts[picked.cfg.ID]++
	}
	if counts["a"] != 300 || counts["b"] != 100 {
		t.Fatalf("expected 300/100 split, got %v", counts)
	}
}

func TestSmoothWRRHasNoWeightCap(t *testing.T) {
	e := &Engine{}
	a := testClone("a", 8, 10, StateHealthy)
	b := testClone("b", 1, 10, StateHealthy)
	counts := map[string]int{}
	for i := 0; i < 900; i++ {
		picked, _ := e.pickSmoothWRR([]*clone{a, b}, time.Now())
		counts[picked.cfg.ID]++
	}
	if counts["a"] != 800 || counts["b"] != 100 {
		t.Fatalf("expected 800/100 split, got %v", counts)
	}
}

func TestClassifyAdmitsDegradedWhenHealthyPoolIsSmall(t *testing.T) {
	healthy := testClone("h1", 1, 10, StateHealthy)
	degraded := testClone("d1", 1, 10, StateDegraded)
	quarantined := testClone("q1", 1, 10, StateQuarantined)

	pools := classifyClones([]*clone{healthy, degraded, quarantined}, nil)
	if len(pools.candidates) != 2 {
		t.Fatalf("one healthy clone should be joined by the degraded one, got %d candidates", len(pools.candidates))
	}
	if len(pools.skipped) != 1 || pools.skipped[0].Reason != string(StateQuarantined) {
		t.Fatalf("quarantined clone must be skipped with its state as reason, got %+v", pools.skipped)
	}

	healthy2 := testClone("h2", 1, 10, StateHealthy)
	pools = classifyClones([]*clone{healthy, healthy2, degraded}, nil)
	if len(pools.candidates) != 2 {
		t.Fatalf("two healthy clones should not need degraded fallbacks, got %d candidates", len(pools.candidates))
	}

	pools = classifyClones([]*clone{degraded, quarantined}, nil)
	if len(pools.candidates) != 1 {
		t.Fatalf("degraded clone must serve when nothing is healthy, got %d candidates", len(pools.candidates))
	}
}

func TestClassifyHonoursExclude(t *testing.T) {
	a := testClone("a", 1, 10, StateHealthy)
	b := testClone("b", 1, 10, StateHealthy)
	pools := classifyClones([]*clone{a, b}, map[string]bool{"a": true})
	if len(pools.candidates) != 1 || pools.candidates[0].cfg.ID != "b" {
		t.Fatalf("excluded clone must not be a candidate")
	}
}

func TestWeightedLeastConnPrefersHeavierClone(t *testing.T) {
	e := &Engine{}
	heavy := testClone("heavy", 4, 10, StateHealthy)
	light := testClone("light", 1, 10, StateHealthy)
	picked, _ := e.choose(StrategyWeightedLeastConn, tuningFor(BalancerBalanced), []*clone{light, heavy})
	if picked.cfg.ID != "heavy" {
		t.Fatalf("expected the heavier clone at equal load, got %s", picked.cfg.ID)
	}
	heavy.activeConns.Store(8)
	picked, _ = e.choose(StrategyWeightedLeastConn, tuningFor(BalancerBalanced), []*clone{light, heavy})
	if picked.cfg.ID != "light" {
		t.Fatalf("expected spill to the light clone once the heavy one is loaded, got %s", picked.cfg.ID)
	}
}

func TestFailoverFallsThroughSaturatedTier(t *testing.T) {
	primary := testClone("primary", 1, 1, StateHealthy)
	backup := testClone("backup", 1, 20, StateHealthy)
	picked, _ := pickFailover([]*clone{backup, primary})
	if picked.cfg.ID != "primary" {
		t.Fatalf("lowest priority tier must win while it has capacity, got %s", picked.cfg.ID)
	}
	primary.activeConns.Store(failoverTierSaturation + 5)
	picked, _ = pickFailover([]*clone{backup, primary})
	if picked.cfg.ID != "backup" {
		t.Fatalf("saturated tier must fall through to the next, got %s", picked.cfg.ID)
	}
}

func TestP2CPicksBetterOfTwo(t *testing.T) {
	e := &Engine{}
	fast := testClone("fast", 1, 10, StateHealthy)
	fast.latencyMs = 40
	slow := testClone("slow", 1, 10, StateHealthy)
	slow.latencyMs = 900
	for i := 0; i < 100; i++ {
		picked, _ := e.choose(StrategyP2C, tuningFor(BalancerBalanced), []*clone{fast, slow})
		if picked.cfg.ID != "fast" {
			t.Fatalf("with two candidates P2C always samples both and must pick the faster one")
		}
	}
}

func TestAdaptiveProfilesWeighFailuresDifferently(t *testing.T) {
	c := testClone("c", 1, 10, StateHealthy)
	c.latencyMs = 100
	c.failPressure = 1
	c.failPressureAt = time.Now()
	stable := c.adaptiveScoreWith(tuningFor(BalancerStable))
	unstable := c.adaptiveScoreWith(tuningFor(BalancerUnstable))
	if unstable <= stable {
		t.Fatalf("unstable profile must penalise failures more: stable=%d unstable=%d", stable, unstable)
	}
}

func TestFailurePressureDecaysByHalfLife(t *testing.T) {
	base := time.Now()
	c := &clone{failPressure: 1, failPressureAt: base}
	got := c.failurePressureAt(base.Add(60*time.Second), 60*time.Second)
	if got < 0.49 || got > 0.51 {
		t.Fatalf("expected ~0.5 after one half-life, got %f", got)
	}
}

func TestStaleLatencyDriftsToDefault(t *testing.T) {
	now := time.Now()
	if got := effectiveLatency(100, now.Add(-10*time.Minute), now); got != unmeasuredLatency {
		t.Fatalf("very old sample should revert to the default, got %f", got)
	}
	if got := effectiveLatency(100, now.Add(-10*time.Second), now); got != 100 {
		t.Fatalf("fresh sample must be trusted, got %f", got)
	}
}

func TestOpeningChannelsCountAsLoad(t *testing.T) {
	c := &clone{}
	c.activeConns.Store(1)
	c.opening.Store(2)
	if c.activeLoad() != 3 {
		t.Fatalf("expected in-flight dials to count as load, got %d", c.activeLoad())
	}
}

func TestRecoveredCloneRampsUp(t *testing.T) {
	c := testClone("c", 1, 10, StateHealthy)
	c.recoveredAt = time.Now()
	if f := c.rampFactor(time.Now()); f > 0.5 {
		t.Fatalf("freshly recovered clone should start with a small share, got %f", f)
	}
	c.recoveredAt = time.Now().Add(-time.Minute)
	if f := c.rampFactor(time.Now()); f != 1 {
		t.Fatalf("settled clone should have a full share, got %f", f)
	}
}

func TestNormalizeNewStrategiesAndProfiles(t *testing.T) {
	if normalizeStrategy("p2c") != StrategyP2C {
		t.Fatal("p2c must be recognised")
	}
	if normalizeStrategy("weighted_least_conn") != StrategyWeightedLeastConn {
		t.Fatal("weighted_least_conn must be recognised")
	}
	if normalizeBalancerProfile("") != BalancerBalanced || normalizeBalancerProfile("unstable") != BalancerUnstable {
		t.Fatal("balancer profile normalisation is wrong")
	}
}
