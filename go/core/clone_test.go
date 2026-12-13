package core

import "testing"

func TestAdaptiveScorePrefersLowerLatency(t *testing.T) {
	fast := &clone{cfg: CloneConfig{Weight: 1, Priority: 10}}
	fast.latencyMs = 50
	slow := &clone{cfg: CloneConfig{Weight: 1, Priority: 10}}
	slow.latencyMs = 200
	if fast.adaptiveScore() >= slow.adaptiveScore() {
		t.Fatalf("fast score %d >= slow score %d", fast.adaptiveScore(), slow.adaptiveScore())
	}
}

func TestAdaptiveScoreHonoursWeight(t *testing.T) {
	plain := &clone{cfg: CloneConfig{Weight: 1, Priority: 10}}
	plain.latencyMs = 100
	weighted := &clone{cfg: CloneConfig{Weight: 2, Priority: 10}}
	weighted.latencyMs = 100
	if weighted.adaptiveScore() >= plain.adaptiveScore() {
		t.Fatalf("weighted score %d >= plain score %d", weighted.adaptiveScore(), plain.adaptiveScore())
	}
}

func TestReconnectOnNetworkChangeOnlySignalsActiveClones(t *testing.T) {
	tests := []struct {
		name  string
		state HealthState
		sess  *cloneSession
		want  bool
	}{
		{name: "connecting", state: StateConnecting, want: false},
		{name: "healthy without session", state: StateHealthy, want: false},
		{name: "healthy", state: StateHealthy, sess: &cloneSession{}, want: true},
		{name: "degraded", state: StateDegraded, sess: &cloneSession{}, want: true},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			c := &clone{
				state:  tt.state,
				sess:   tt.sess,
				notify: make(chan struct{}, 1),
			}
			if got := c.reconnectOnNetworkChange(); got != tt.want {
				t.Fatalf("reconnectOnNetworkChange() = %t, want %t", got, tt.want)
			}
			if got := len(c.notify) == 1; got != tt.want {
				t.Fatalf("notification queued = %t, want %t", got, tt.want)
			}
		})
	}
}
