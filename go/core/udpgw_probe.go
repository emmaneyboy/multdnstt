package core

import (
	"errors"
	"net"
	"time"
)

// UDPGW status must not depend on user traffic: every connected clone is
// re-verified with a small real DNS query through its own gateway channel.
const (
	udpgwProbeInterval = 20 * time.Second
	udpgwProbeTimeout  = 10 * time.Second
	udpgwProbeMaxFails = 2
)

var udpgwProbeTargets = []*net.UDPAddr{
	{IP: net.IPv4(1, 1, 1, 1), Port: 53},
	{IP: net.IPv4(8, 8, 8, 8), Port: 53},
}

// udpgwProbeClient is a sentinel owner; real SOCKS clients never use 0.0.0.0:0.
var udpgwProbeClient = &net.UDPAddr{IP: net.IPv4zero, Port: 0}

// udpgwProbeQuery asks for the root NS records.
var udpgwProbeQuery = []byte{
	0x6d, 0x64, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00,
	0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01,
}

func (m *udpgwManager) probeLoop() {
	defer m.wg.Done()
	// Short first delay, then a steady cadence. Ticking at 3 s also picks up
	// newly connected or reconnected clones quickly.
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-m.ctx.Done():
			return
		case <-ticker.C:
			for _, c := range m.eng.cloneList() {
				if !c.usable(nil) && !c.degradedUsable(nil) {
					continue
				}
				if !m.claimProbe(c.cfg.ID, time.Now()) {
					continue
				}
				m.wg.Add(1)
				go func(c *clone) {
					defer m.wg.Done()
					m.probeClone(c)
				}(c)
			}
		}
	}
}

// claimProbe reports whether a clone is due, and reserves the slot.
func (m *udpgwManager) claimProbe(id string, now time.Time) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.nextProbe == nil {
		m.nextProbe = make(map[string]time.Time)
	}
	if now.Before(m.nextProbe[id]) {
		return false
	}
	// Covers a slow channel open so probes for one clone never overlap.
	m.nextProbe[id] = now.Add(time.Hour)
	return true
}

func (m *udpgwManager) probeClone(c *clone) {
	id := c.cfg.ID
	defer func() {
		m.mu.Lock()
		m.nextProbe[id] = time.Now().Add(udpgwProbeInterval)
		m.mu.Unlock()
	}()

	s, err := m.session(c)
	if err != nil {
		return // session() already marked the clone degraded.
	}
	started := time.Now()
	for _, dst := range udpgwProbeTargets {
		if err := s.sendProbe(dst); err != nil {
			s.closeWithError(err)
			return
		}
	}

	poll := time.NewTicker(250 * time.Millisecond)
	defer poll.Stop()
	deadline := time.After(udpgwProbeTimeout)
	for {
		select {
		case <-m.ctx.Done():
			return
		case <-poll.C:
			if m.verifiedSince(id, started) {
				m.finishProbe(id, s, true)
				return
			}
		case <-deadline:
			m.finishProbe(id, s, m.verifiedSince(id, started))
			return
		}
	}
}

func (m *udpgwManager) verifiedSince(id string, t time.Time) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	at := m.cloneHealth[id].verifiedAt
	return !at.IsZero() && !at.Before(t)
}

// finishProbe tolerates one lost probe before declaring the path dead.
func (m *udpgwManager) finishProbe(id string, s *udpgwSession, ok bool) {
	m.mu.Lock()
	if m.probeFails == nil {
		m.probeFails = make(map[string]int)
	}
	// A session replaced or removed during the probe says nothing about the
	// current one.
	if m.sessions[id] != s {
		m.mu.Unlock()
		return
	}
	if ok {
		delete(m.probeFails, id)
		m.mu.Unlock()
		return
	}
	m.probeFails[id]++
	if m.probeFails[id] < udpgwProbeMaxFails {
		m.mu.Unlock()
		return
	}
	delete(m.probeFails, id)
	delete(m.sessions, id)
	m.mu.Unlock()

	m.markCloneUnavailable(id, errors.New("UDPGW probe timed out: no UDP reply"))
	s.close()
}

func (s *udpgwSession) sendProbe(dst *net.UDPAddr) error {
	conID, err := s.conIDFor(dst, udpgwProbeClient, nil)
	if err != nil {
		return err
	}
	frame, err := encodeUDPGWFrame(dst, udpgwProbeQuery, conID, 0)
	if err != nil {
		return err
	}
	s.mu.Lock()
	if owner, ok := s.owners[conID]; ok {
		owner.probe = true
		owner.lastSent = time.Now()
		owner.lastSeen = owner.lastSent
		s.owners[conID] = owner
	}
	s.mu.Unlock()
	return s.writeFrame(frame)
}
