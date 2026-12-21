package core

import "testing"

func TestCapacityAdjustmentSeparatesFastFromSlow(t *testing.T) {
	idle := 0.0
	slow := capacityAdjustment(30*1024, idle)
	fast := capacityAdjustment(150*1024, idle)
	if !(fast < slow) {
		t.Fatalf("150 KB/s clone should score better than 30 KB/s: fast=%v slow=%v", fast, slow)
	}
	if got := capacityAdjustment(0, 0); got != 0 {
		t.Fatalf("unmeasured clone adjustment = %v, want 0", got)
	}
}

func TestCapacityAdjustmentPenalisesSaturation(t *testing.T) {
	peak := 100.0 * 1024
	idle := capacityAdjustment(peak, 0)
	busy := capacityAdjustment(peak, peak)
	if !(busy > idle) {
		t.Fatalf("saturated clone should score worse than idle: busy=%v idle=%v", busy, idle)
	}
	if over := capacityAdjustment(peak, peak*5); over != busy {
		t.Fatalf("utilisation must clamp at 1: over=%v busy=%v", over, busy)
	}
}

func TestCapacityAdjustmentBounded(t *testing.T) {
	for _, peak := range []float64{1, 1024, 1 << 20, 1 << 30} {
		adj := capacityAdjustment(peak, peak)
		if adj < -capacityBonusMax || adj > utilizationPenaltyMax {
			t.Fatalf("adjustment %v out of bounds for peak %v", adj, peak)
		}
	}
}
