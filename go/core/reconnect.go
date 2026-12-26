package core

import (
	"sync"
	"time"
)

type reconnectResultKind int

const (
	reconnectDenied reconnectResultKind = iota
	reconnectAccepted
	reconnectCoalesced
	reconnectBlockedByCooldown
)

type reconnectResult struct {
	Kind       reconnectResultKind
	Reason     string
	RetryAfter time.Duration
}

// reconnectGate serialises reconnect decisions for one clone. The supervisor
// remains the only goroutine that tears down or establishes a transport, while
// this gate coalesces simultaneous requests and enforces the cooldown window.
type reconnectGate struct {
	mu  sync.Mutex
	now func() time.Time

	inFlight         bool
	acceptedReason   string
	acceptedEvidence bool
	lastReconnectAt  time.Time
	closed           bool

	requests        int
	accepted        int
	coalesced       int
	blockedCooldown int
}

func (g *reconnectGate) clock() time.Time {
	if g.now != nil {
		return g.now()
	}
	return time.Now()
}

func (g *reconnectGate) request(cooldown time.Duration, reason string, evidence bool) reconnectResult {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.requests++
	if g.closed {
		return reconnectResult{Kind: reconnectDenied}
	}
	if g.inFlight {
		g.coalesced++
		return reconnectResult{Kind: reconnectCoalesced, Reason: g.acceptedReason}
	}
	now := g.clock()
	// Cooldown throttles repeated probe-driven reconnect requests. Hard
	// evidence (session terminated, network change, proxied transport errors,
	// manual recovery) must be able to rebuild a transport that is already
	// known to be unusable or stale.
	if !evidence && !g.lastReconnectAt.IsZero() && cooldown > 0 {
		if elapsed := now.Sub(g.lastReconnectAt); elapsed < cooldown {
			g.blockedCooldown++
			return reconnectResult{
				Kind:       reconnectBlockedByCooldown,
				Reason:     reason,
				RetryAfter: cooldown - elapsed,
			}
		}
	}
	g.inFlight = true
	g.acceptedReason = reason
	g.acceptedEvidence = evidence
	g.accepted++
	return reconnectResult{Kind: reconnectAccepted, Reason: reason}
}

// markSessionInstalled closes the current reconnect cycle and starts the
// cooldown from the moment the replacement session became usable. It also
// absorbs requests that raced with the initial connect.
func (g *reconnectGate) markSessionInstalled() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.inFlight = false
	g.acceptedReason = ""
	g.acceptedEvidence = false
	g.lastReconnectAt = g.clock()
}

// finishCycle clears an in-flight reconnect without starting a session (for
// example when the engine is stopped or a connection attempt is abandoned).
func (g *reconnectGate) finishCycle(installed bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.inFlight = false
	g.acceptedReason = ""
	g.acceptedEvidence = false
	if installed {
		g.lastReconnectAt = g.clock()
	}
}

// close permanently disables the gate for a stopped clone. Manual disconnect
// is final: a reconnect request that raced with stop can no longer open a new
// cycle after the last accepted one, and all later requests are denied.
func (g *reconnectGate) close() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.closed = true
	g.inFlight = false
	g.acceptedReason = ""
	g.acceptedEvidence = false
}

func (g *reconnectGate) clearCooldown() {
	g.mu.Lock()
	g.lastReconnectAt = time.Time{}
	g.mu.Unlock()
}

func (g *reconnectGate) currentReason() string {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.acceptedReason
}

func (g *reconnectGate) pendingAccepted() (string, bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.inFlight && g.acceptedReason != "" {
		return g.acceptedReason, true
	}
	return "", false
}

func (g *reconnectGate) stats() (requests, accepted, coalesced, blocked int, inFlight bool) {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.requests, g.accepted, g.coalesced, g.blockedCooldown, g.inFlight
}
