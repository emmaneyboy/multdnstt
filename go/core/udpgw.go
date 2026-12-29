package core

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

// badvpn udpgw protocol (protocol/udpgw_proto.h):
//
//	packetproto: uint16 little-endian payload length
//	payload:     flags(1) | conid(2, little-endian) | address | udp payload
//	address:     4-byte IPv4 + 2-byte port, or 16-byte IPv6 + 2-byte port
const (
	udpgwFlagKeepAlive = 1 << 0
	udpgwFlagRebind    = 1 << 1
	udpgwFlagDNS       = 1 << 2
	udpgwFlagIPv6      = 1 << 3

	udpgwAssociationIdleTimeout = 2 * time.Minute
)

// udpgwManager pins UDP forwarding to one healthy clone at a time and
// re-pins automatically whenever that clone degrades or dies.
type udpgwManager struct {
	eng *Engine

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup
	ln     net.Listener

	mu        sync.Mutex
	sessions  map[string]*udpgwSession
	opening   map[string]*udpgwSessionOpen
	cloneHealth map[string]udpgwCloneHealth
	closed    bool
	nextProbe  map[string]time.Time
	probeFails map[string]int
	pinned    string
	datagrams int64
	failovers int64
	lastErr   string
}

const udpgwRetryAfter = 30 * time.Second

type udpgwCloneHealth struct {
	state      string
	lastErr    string
	verifiedAt time.Time
	retryAfter time.Time
}

type udpgwSessionOpen struct {
	done    chan struct{}
	session *udpgwSession
	err     error
}

func newUDPGWManager(e *Engine) *udpgwManager {
	return &udpgwManager{
		eng:         e,
		sessions:    make(map[string]*udpgwSession),
		opening:     make(map[string]*udpgwSessionOpen),
		cloneHealth: make(map[string]udpgwCloneHealth),
	}
}

func (m *udpgwManager) start(parent context.Context) {
	cfg := m.eng.config()
	if !cfg.UdpGwEnabled {
		m.eng.logs.infof("udpgw", "udp gateway disabled by settings")
		return
	}
	if parent == nil {
		return
	}
	m.ctx, m.cancel = context.WithCancel(parent)

	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(cfg.UdpGwPort))
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		m.setErr(err)
		m.eng.logs.warnf("udpgw", "local udpgw bridge on %s unavailable: %v", addr, err)
	} else {
		m.ln = ln
		m.wg.Add(1)
		go m.acceptLoop()
		m.eng.logs.infof("udpgw", "udpgw bridge listening on %s -> pinned clone:%s", addr, cfg.UdpGwRemote)
	}

	m.wg.Add(1)
	go m.maintenanceLoop()

	m.wg.Add(1)
	go m.probeLoop()
}

func (m *udpgwManager) close() {
	if m.cancel != nil {
		m.cancel()
	}
	if m.ln != nil {
		_ = m.ln.Close()
	}
	m.mu.Lock()
	sessions := make([]*udpgwSession, 0, len(m.sessions))
	for _, s := range m.sessions {
		sessions = append(sessions, s)
	}
	m.sessions = make(map[string]*udpgwSession)
	m.pinned = ""
	m.closed = true
	m.mu.Unlock()
	for _, s := range sessions {
		s.close()
	}
	done := make(chan struct{})
	go func() {
		m.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
	}
}

func (m *udpgwManager) acceptLoop() {
	defer m.wg.Done()
	for {
		conn, err := m.ln.Accept()
		if err != nil {
			if m.ctx != nil && m.ctx.Err() != nil {
				return
			}
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if tc, ok := conn.(*net.TCPConn); ok {
			cfg := m.eng.config()
			_ = tc.SetNoDelay(cfg.TCPNoDelay)
			if cfg.SendBufferKB > 0 {
				_ = tc.SetWriteBuffer(cfg.sendBufferBytes())
			}
			if cfg.RecvBufferKB > 0 {
				_ = tc.SetReadBuffer(cfg.recvBufferBytes())
			}
		}
		m.wg.Add(1)
		go func() {
			defer m.wg.Done()
			m.proxyLocal(conn)
		}()
	}
}

// proxyLocal makes 127.0.0.1:<udpgwPort> a transparent forwarder to the
// pinned clone's 127.0.0.1:7300 over a direct-tcpip channel.
func (m *udpgwManager) proxyLocal(conn net.Conn) {
	defer conn.Close()
	c := m.pick(nil)
	if c == nil {
		return
	}
	cfg := m.eng.config()
	timeout := 30 * time.Second
	if seconds := cfg.ConnectTimeoutSec; seconds > 0 {
		timeout = time.Duration(seconds) * time.Second
	}
	ctx, cancel := context.WithTimeout(m.ctx, timeout)
	defer cancel()
	remote, err := c.dialRaw(ctx, cfg.UdpGwRemote)
	if err != nil {
		m.setErr(err)
		m.eng.logs.debugf("udpgw", "local bridge dial failed: %v", err)
		return
	}
	c.markTraffic()
	defer remote.Close()
	pipeConns(conn, remote)
}

func (m *udpgwManager) maintenanceLoop() {
	defer m.wg.Done()
	// badvpn disconnects a client after 20 s without traffic, so keepalives
	// must be comfortably below that. The pin is also re-checked every tick
	// and immediately via onCloneDegraded().
	ticker := time.NewTicker(8 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-m.ctx.Done():
			return
		case <-ticker.C:
			// Re-check the pin every 8 s tick: a degraded clone must not keep
			// UDP pinned for the old ~24 s cadence.
			m.mu.Lock()
			pinned := m.pinned
			m.mu.Unlock()
			if pinned != "" {
				c := m.eng.cloneByID(pinned)
				if c == nil || !c.usable(nil) {
					m.eng.logs.warnf("udpgw", "pinned clone is unhealthy; re-pinning UDP")
					m.pick(nil)
				}
			} else if len(m.udpCandidates(nil, true)) > 0 {
				// A probe verified a path: show a pin without waiting for traffic.
				m.pick(nil)
			}

			m.mu.Lock()
			sessions := make([]*udpgwSession, 0, len(m.sessions))
			for _, s := range m.sessions {
				sessions = append(sessions, s)
			}
			m.mu.Unlock()

			for _, s := range sessions {
				if err := s.keepAlive(); err != nil {
					s.closeWithError(err)
				}
			}
		}
	}
}

// pick returns the sticky clone, re-pinning only when the current pin is no
// longer healthy.
func (m *udpgwManager) pick(exclude map[string]bool) *clone {
	m.mu.Lock()
	pinnedID := m.pinned
	pinnedHealth := m.cloneHealth[pinnedID]
	m.mu.Unlock()

	if pinnedID != "" && (exclude == nil || !exclude[pinnedID]) &&
		(pinnedHealth.state == "" || pinnedHealth.state == "unknown" || pinnedHealth.state == "checking" || pinnedHealth.state == "healthy") {
		if c := m.eng.cloneByID(pinnedID); c != nil && c.usable(nil) {
			return c
		}
	}
	c := m.eng.pickCloneFrom(m.udpCandidates(exclude, true), exclude)
	if c == nil {
		c = m.eng.pickCloneFrom(m.udpCandidates(exclude, false), exclude)
	}
	if c == nil {
		m.setErr(errors.New("no clone with an available UDP gateway path; check the remote badvpn udpgw listener"))
		return nil
	}
	m.mu.Lock()
	if m.pinned != "" && m.pinned != c.cfg.ID {
		m.failovers++
		m.eng.logs.warnf("udpgw", "UDP failover -> clone %s", c.cfg.Name)
	} else {
		m.eng.logs.infof("udpgw", "UDP pinned to clone %s", c.cfg.Name)
	}
	m.pinned = c.cfg.ID
	if health := m.cloneHealth[c.cfg.ID]; health.state == "" {
		health.state = "unknown"
		m.cloneHealth[c.cfg.ID] = health
	}
	m.mu.Unlock()
	return c
}

func (m *udpgwManager) udpCandidates(exclude map[string]bool, verifiedOnly bool) []*clone {
	clones := m.eng.cloneList()
	now := time.Now()
	out := make([]*clone, 0, len(clones))
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, c := range clones {
		if exclude != nil && exclude[c.cfg.ID] {
			continue
		}
		if !c.usable(nil) && !c.degradedUsable(nil) {
			continue
		}
		health := m.cloneHealth[c.cfg.ID]
		switch health.state {
		case "healthy":
			out = append(out, c)
		case "degraded":
			if !verifiedOnly && !now.Before(health.retryAfter) {
				health.state = "unknown"
				m.cloneHealth[c.cfg.ID] = health
				out = append(out, c)
			}
		case "", "unknown", "checking":
			if !verifiedOnly {
				out = append(out, c)
			}
		}
	}
	return out
}

// selectClone keeps flows pinned when sticky UDP is enabled; otherwise each
// datagram is balanced independently by the configured strategy.
func (m *udpgwManager) selectClone(exclude map[string]bool) *clone {
	cfg := m.eng.config()
	if cfg.StickyUDP {
		return m.pick(exclude)
	}
	c := m.eng.pickCloneFrom(m.udpCandidates(exclude, true), exclude)
	if c == nil {
		c = m.eng.pickCloneFrom(m.udpCandidates(exclude, false), exclude)
	}
	if c == nil {
		m.setErr(errors.New("no clone with an available UDP gateway path; check the remote badvpn udpgw listener"))
	}
	return c
}

func (m *udpgwManager) session(c *clone) (*udpgwSession, error) {
	m.mu.Lock()
	if m.closed {
		m.mu.Unlock()
		return nil, errors.New("udp gateway is closed")
	}
	existing := m.sessions[c.cfg.ID]
	if existing != nil && !existing.closed.Load() {
		m.mu.Unlock()
		return existing, nil
	}
	if pending := m.opening[c.cfg.ID]; pending != nil {
		done := pending.done
		ctx := m.ctx
		m.mu.Unlock()
		if ctx == nil {
			ctx = context.Background()
		}
		select {
		case <-done:
			return pending.session, pending.err
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if m.opening == nil {
		m.opening = make(map[string]*udpgwSessionOpen)
	}
	pending := &udpgwSessionOpen{done: make(chan struct{})}
	m.opening[c.cfg.ID] = pending
	m.mu.Unlock()

	cfg := m.eng.config()
	ctx := m.ctx
	if ctx == nil {
		ctx = context.Background()
	}
	dialTimeout := 25 * time.Second
	if seconds := cfg.ConnectTimeoutSec; seconds > 0 {
		dialTimeout = time.Duration(seconds) * time.Second
	}
	dialCtx, cancel := context.WithTimeout(ctx, dialTimeout)
	conn, err := c.dialRaw(dialCtx, cfg.UdpGwRemote)
	cancel()
	if err != nil {
		err = fmt.Errorf("open udpgw channel: %w", err)
		m.markCloneUnavailable(c.cfg.ID, err)
		m.mu.Lock()
		delete(m.opening, c.cfg.ID)
		pending.err = err
		close(pending.done)
		m.mu.Unlock()
		return nil, err
	}
	s := newUDPGWSession(m, c, conn)
	m.mu.Lock()
	if m.closed {
		delete(m.opening, c.cfg.ID)
		pending.err = errors.New("udp gateway is closed")
		close(pending.done)
		m.mu.Unlock()
		s.close()
		return nil, pending.err
	}
	m.sessions[c.cfg.ID] = s
	health := m.cloneHealth[c.cfg.ID]
	if health.state != "healthy" {
		health.state = "checking"
	}
	m.cloneHealth[c.cfg.ID] = health
	delete(m.opening, c.cfg.ID)
	pending.session = s
	close(pending.done)
	m.mu.Unlock()
	s.start()
	return s, nil
}

func (m *udpgwManager) send(dst *net.UDPAddr, payload []byte, client *net.UDPAddr, replyAlias net.IP) error {
	if !m.eng.config().UdpGwEnabled {
		return errors.New("udp gateway is disabled in settings")
	}
	var lastErr error
	exclude := make(map[string]bool)
	for attempt, maxAttempts := 0, len(m.eng.cloneList()); attempt < maxAttempts; attempt++ {
		c := m.selectClone(exclude)
		if c == nil {
			break
		}
		exclude[c.cfg.ID] = true
		s, err := m.session(c)
		if err != nil {
			lastErr = err
			m.setErr(err)
			continue
		}
		if err := s.send(dst, payload, client, replyAlias); err != nil {
			lastErr = err
			m.setErr(err)
			m.markCloneUnavailable(c.cfg.ID, err)
			s.closeWithError(err)
			m.mu.Lock()
			if m.sessions[c.cfg.ID] == s {
				delete(m.sessions, c.cfg.ID)
			}
			m.mu.Unlock()
			continue
		}
		c.txBytes.Add(int64(len(payload)))
		c.touchTraffic()
		m.mu.Lock()
		m.datagrams++
		m.mu.Unlock()
		return nil
	}
	if lastErr == nil {
		lastErr = errors.New("no clone with an available UDP gateway path; UDPGW is verified only after a matching real UDP reply")
	}
	return lastErr
}

func (m *udpgwManager) handleReply(cloneID string, src *net.UDPAddr, payload []byte, owner *udpgwOwner) {
	if owner == nil || owner.client == nil {
		m.eng.logs.debugf("udpgw", "reply for clone %s dropped: unknown or expired connection ID", cloneID)
		return
	}
	if owner.expectedAddr == "" || src.String() != owner.expectedAddr ||
		owner.lastSent.IsZero() || time.Since(owner.lastSent) > udpgwAssociationIdleTimeout {
		m.eng.logs.debugf("udpgw", "reply for clone %s dropped: source does not match a recent UDP request", cloneID)
		return
	}
	if owner.replyAlias != nil {
		src = &net.UDPAddr{IP: append(net.IP(nil), owner.replyAlias...), Port: src.Port}
	}
	if c := m.eng.cloneByID(cloneID); c != nil {
		if !owner.probe {
			c.rxBytes.Add(int64(len(payload)))
			c.markTraffic()
		}
	}
	m.markCloneVerified(cloneID)
	if owner.probe {
		return
	}
	m.eng.deliverUDP(src, payload, owner.client)
}

func (m *udpgwManager) markCloneVerified(id string) {
	m.mu.Lock()
	health := m.cloneHealth[id]
	health.state = "healthy"
	health.lastErr = ""
	health.retryAfter = time.Time{}
	health.verifiedAt = time.Now()
	m.cloneHealth[id] = health
	m.lastErr = ""
	m.mu.Unlock()
}

func (m *udpgwManager) markCloneUnavailable(id string, err error) {
	if err == nil {
		return
	}
	m.mu.Lock()
	health := m.cloneHealth[id]
	health.state = "degraded"
	health.lastErr = err.Error()
	health.retryAfter = time.Now().Add(udpgwRetryAfter)
	m.cloneHealth[id] = health
	if m.pinned == id {
		m.pinned = ""
	}
	m.lastErr = err.Error()
	m.mu.Unlock()
}

func (m *udpgwManager) cloneHealthSnapshot(id string) (string, string, int64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	health := m.cloneHealth[id]
	if health.state == "" {
		health.state = "unknown"
	}
	verifiedAtMs := int64(0)
	if !health.verifiedAt.IsZero() {
		verifiedAtMs = health.verifiedAt.UnixMilli()
	}
	return health.state, health.lastErr, verifiedAtMs
}

func (m *udpgwManager) onCloneDown(id string) {
	m.mu.Lock()
	s := m.sessions[id]
	delete(m.sessions, id)
	// A reconnected clone must be verified again, not inherit the old result.
	delete(m.cloneHealth, id)
	delete(m.probeFails, id)
	delete(m.nextProbe, id)
	if m.pinned == id {
		m.pinned = ""
	}
	m.mu.Unlock()
	if s != nil {
		s.close()
	}
}

// onCloneDegraded re-pins UDP as soon as the pinned clone degrades instead of
// waiting for the next datagram or maintenance tick.
func (m *udpgwManager) onCloneDegraded(id string) {
	if m == nil || m.eng == nil {
		return
	}
	m.mu.Lock()
	isPinned := m.pinned == id
	m.mu.Unlock()
	if !isPinned {
		return
	}
	m.eng.logs.warnf("udpgw", "pinned clone degraded; re-pinning UDP immediately")
	if c := m.pick(nil); c == nil {
		m.mu.Lock()
		if m.pinned == id {
			m.pinned = ""
		}
		m.mu.Unlock()
	}
}

func (m *udpgwManager) resetStats() {
	m.mu.Lock()
	m.datagrams = 0
	m.failovers = 0
	m.mu.Unlock()
}

func (m *udpgwManager) setErr(err error) {
	if err == nil {
		return
	}
	m.mu.Lock()
	m.lastErr = err.Error()
	m.mu.Unlock()
}

func (m *udpgwManager) snapshot() UdpGwSnapshot {
	cfg := m.eng.config()
	m.mu.Lock()
	sessions := len(m.sessions)
	pinned := m.pinned
	out := UdpGwSnapshot{
		Enabled:        cfg.UdpGwEnabled,
		PinnedCloneID:  pinned,
		Datagrams:      m.datagrams,
		Failovers:      m.failovers,
		ActiveSessions: sessions,
		LocalAddr:      net.JoinHostPort("127.0.0.1", strconv.Itoa(cfg.UdpGwPort)),
		LastError:      m.lastErr,
		Clones:         make([]UdpGwCloneSnapshot, 0),
	}
	m.mu.Unlock()
	if pinned != "" {
		if c := m.eng.cloneByID(pinned); c != nil {
			out.PinnedCloneName = c.cfg.Name
		}
	}
	verified := 0
	candidates := 0
	degraded := 0
	pinnedHealthy := false
	for _, c := range m.eng.cloneList() {
		state, lastErr, verifiedAt := m.cloneHealthSnapshot(c.cfg.ID)
		transportAvailable := c.usable(nil) || c.degradedUsable(nil)
		if transportAvailable {
			switch state {
			case "healthy":
				verified++
				if c.cfg.ID == pinned && c.usable(nil) {
					pinnedHealthy = true
				}
			case "unknown", "checking":
				candidates++
			case "degraded":
				if !m.cloneRetryCoolingDown(c.cfg.ID) {
					candidates++
				}
				degraded++
			}
		}
		out.Clones = append(out.Clones, UdpGwCloneSnapshot{
			ID: c.cfg.ID, Name: c.cfg.Name, Health: state, LastError: lastErr, VerifiedAtMs: verifiedAt,
		})
	}
	out.VerifiedClones = verified
	out.CandidateClones = candidates
	out.PinnedHealthy = pinned != "" && pinnedHealthy
	switch {
	case !cfg.UdpGwEnabled:
		out.Health = "disabled"
	case verified > 0 && (pinned == "" || pinnedHealthy):
		out.Health = "healthy"
	case candidates > 0:
		out.Health = "checking"
	case degraded > 0 || pinned != "" || out.LastError != "":
		out.Health = "unavailable"
	default:
		out.Health = "unavailable"
	}
	return out
}

func (m *udpgwManager) cloneRetryCoolingDown(id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return time.Now().Before(m.cloneHealth[id].retryAfter)
}

// udpgwSend is used by the SOCKS5 UDP relay. The client address identifies the
// SOCKS UDP association (hev uses one per flow) that owns the datagram.
func (e *Engine) udpgwSend(dst *net.UDPAddr, payload []byte, client *net.UDPAddr, replyAlias net.IP) error {
	e.mu.Lock()
	m := e.udpgw
	e.mu.Unlock()
	if m == nil {
		return errors.New("udp gateway is disabled")
	}
	return m.send(dst, payload, client, replyAlias)
}

type udpgwSession struct {
	mgr     *udpgwManager
	cloneID string
	conn    net.Conn

	writeMu sync.Mutex
	mu      sync.Mutex
	conIDs  map[string]uint16
	owners  map[uint16]udpgwOwner
	next    uint16
	closed  atomic.Bool
}

type udpgwOwner struct {
	client   *net.UDPAddr
	replyAlias net.IP
	expectedAddr string
	lastSent time.Time
	key      string
	lastSeen time.Time
	probe    bool
}

func newUDPGWSession(m *udpgwManager, c *clone, conn net.Conn) *udpgwSession {
	return &udpgwSession{
		mgr:     m,
		cloneID: c.cfg.ID,
		conn:    conn,
		conIDs:  make(map[string]uint16),
		owners:  make(map[uint16]udpgwOwner),
		next:    uint16(time.Now().UnixNano() & 0x3fff),
	}
}

func (s *udpgwSession) start() {
	go s.readLoop()
}

// conIDFor allocates a gateway connection per SOCKS UDP association and
// destination. Expired associations are reclaimed before allocating an ID.
func (s *udpgwSession) conIDFor(dst *net.UDPAddr, client *net.UDPAddr, replyAlias net.IP) (uint16, error) {
	if client == nil {
		return 0, errors.New("udp association has no client address")
	}
	key := dst.String()
	key = client.String() + "|" + key
	if replyAlias != nil {
		key += "|" + replyAlias.String()
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	for id, owner := range s.owners {
		if now.Sub(owner.lastSeen) > udpgwAssociationIdleTimeout {
			delete(s.owners, id)
			delete(s.conIDs, owner.key)
		}
	}
	if id, ok := s.conIDs[key]; ok {
		if owner, exists := s.owners[id]; exists {
			owner.lastSeen = now
			owner.expectedAddr = dst.String()
			owner.replyAlias = append(net.IP(nil), replyAlias...)
			s.owners[id] = owner
			return id, nil
		}
		delete(s.conIDs, key)
	}
	for attempts := 0; attempts < 1<<16; attempts++ {
		s.next++
		if s.next == 0 {
			s.next++
		}
		if _, exists := s.owners[s.next]; exists {
			continue
		}
		cp := *client
		s.conIDs[key] = s.next
		s.owners[s.next] = udpgwOwner{
			client: &cp, replyAlias: append(net.IP(nil), replyAlias...),
			expectedAddr: dst.String(), key: key, lastSeen: now,
		}
		return s.next, nil
	}
	return 0, errors.New("udp gateway connection ID space exhausted")
}

func (s *udpgwSession) ownerFor(conID uint16) *udpgwOwner {
	s.mu.Lock()
	defer s.mu.Unlock()
	owner, ok := s.owners[conID]
	if !ok || time.Since(owner.lastSeen) > udpgwAssociationIdleTimeout {
		if ok {
			delete(s.owners, conID)
			delete(s.conIDs, owner.key)
		}
		return nil
	}
	cp := *owner.client
	owner.client = &cp
	owner.replyAlias = append(net.IP(nil), owner.replyAlias...)
	return &owner
}

func (s *udpgwSession) send(dst *net.UDPAddr, payload []byte, client *net.UDPAddr, replyAlias net.IP) error {
	conID, err := s.conIDFor(dst, client, replyAlias)
	if err != nil {
		return err
	}
	frame, err := encodeUDPGWFrame(dst, payload, conID, 0)
	if err != nil {
		return err
	}
	sentAt := time.Now()
	s.mu.Lock()
	if owner, ok := s.owners[conID]; ok {
		owner.lastSent = sentAt
		owner.lastSeen = sentAt
		s.owners[conID] = owner
	}
	s.mu.Unlock()
	if err := s.writeFrame(frame); err != nil {
		s.mu.Lock()
		if owner, ok := s.owners[conID]; ok && owner.lastSent.Equal(sentAt) {
			owner.lastSent = time.Time{}
			s.owners[conID] = owner
		}
		s.mu.Unlock()
		return err
	}
	return nil
}

func (s *udpgwSession) keepAlive() error {
	frame, err := encodeUDPGWFrame(nil, nil, 0, udpgwFlagKeepAlive)
	if err != nil {
		return err
	}
	return s.writeFrame(frame)
}

func (s *udpgwSession) writeFrame(frame []byte) error {
	if s.closed.Load() {
		return errors.New("udpgw session closed")
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	_ = s.conn.SetWriteDeadline(time.Now().Add(20 * time.Second))
	for len(frame) > 0 {
		n, err := s.conn.Write(frame)
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		frame = frame[n:]
	}
	return nil
}

func (s *udpgwSession) readLoop() {
	var readErr error
	defer func() {
		unexpected := !s.closed.Swap(true)
		_ = s.conn.Close()
		s.mgr.mu.Lock()
		if s.mgr.sessions[s.cloneID] == s {
			delete(s.mgr.sessions, s.cloneID)
		}
		s.mgr.mu.Unlock()
		if unexpected && readErr != nil {
			s.mgr.markCloneUnavailable(s.cloneID, fmt.Errorf("UDPGW protocol channel closed: %w", readErr))
		}
	}()

	header := make([]byte, 2)
	for {
		if _, err := io.ReadFull(s.conn, header); err != nil {
			readErr = err
			return
		}
		n := int(binary.LittleEndian.Uint16(header))
		if n < 3 || n > 65535 {
			readErr = fmt.Errorf("invalid UDPGW frame length %d", n)
			return
		}
		payload := make([]byte, n)
		if _, err := io.ReadFull(s.conn, payload); err != nil {
			readErr = err
			return
		}
		flags := payload[0]
		if flags & ^byte(udpgwFlagKeepAlive|udpgwFlagRebind|udpgwFlagDNS|udpgwFlagIPv6) != 0 {
			readErr = fmt.Errorf("invalid UDPGW flags 0x%02x", flags)
			return
		}
		if flags&udpgwFlagKeepAlive != 0 {
			continue
		}
		// The gateway echoes the conid so a reply can be mapped back to the
		// SOCKS UDP association that created the flow.
		conID := binary.LittleEndian.Uint16(payload[1:3])
		off := 3
		var dst *net.UDPAddr
		if flags&udpgwFlagIPv6 != 0 {
			if len(payload) < off+18 {
				readErr = errors.New("truncated UDPGW IPv6 reply")
				return
			}
			ip := net.IP(append([]byte(nil), payload[off:off+16]...))
			port := int(binary.BigEndian.Uint16(payload[off+16 : off+18]))
			dst = &net.UDPAddr{IP: ip, Port: port}
			off += 18
		} else {
			if len(payload) < off+6 {
				readErr = errors.New("truncated UDPGW IPv4 reply")
				return
			}
			ip := net.IP(append([]byte(nil), payload[off:off+4]...))
			port := int(binary.BigEndian.Uint16(payload[off+4 : off+6]))
			dst = &net.UDPAddr{IP: ip, Port: port}
			off += 6
		}
		if off > len(payload) || dst == nil || dst.IP == nil || dst.Port <= 0 {
			readErr = errors.New("invalid UDPGW reply source address")
			return
		}
		data := make([]byte, len(payload)-off)
		copy(data, payload[off:])
		s.mgr.handleReply(s.cloneID, dst, data, s.ownerFor(conID))
	}
}

func (s *udpgwSession) closeWithError(err error) {
	if err == nil {
		err = errors.New("udpgw session closed")
	}
	if s.closed.Swap(true) {
		return
	}
	s.mgr.setErr(err)
	s.mgr.markCloneUnavailable(s.cloneID, err)
	s.mgr.eng.logs.debugf("udpgw", "session for clone %s closed: %v", s.cloneID, err)
	_ = s.conn.Close()
}

func (s *udpgwSession) close() {
	if s.closed.Swap(true) {
		return
	}
	_ = s.conn.Close()
}

func encodeUDPGWFrame(dst *net.UDPAddr, payload []byte, conID uint16, flags byte) ([]byte, error) {
	if len(payload) > 60000 {
		return nil, errors.New("udp payload too large")
	}
	addr := make([]byte, 0, 18)
	if dst != nil {
		if ip4 := dst.IP.To4(); ip4 != nil {
			addr = append(addr, ip4...)
			port := make([]byte, 2)
			binary.BigEndian.PutUint16(port, uint16(dst.Port))
			addr = append(addr, port...)
		} else {
			ip16 := dst.IP.To16()
			if ip16 == nil {
				return nil, errors.New("invalid destination ip")
			}
			addr = append(addr, ip16...)
			port := make([]byte, 2)
			binary.BigEndian.PutUint16(port, uint16(dst.Port))
			addr = append(addr, port...)
			flags |= udpgwFlagIPv6
		}
	}
	total := 3 + len(addr) + len(payload)
	if total > 65535 {
		return nil, errors.New("udpgw frame too large")
	}
	frame := make([]byte, 2+total)
	binary.LittleEndian.PutUint16(frame[0:2], uint16(total))
	frame[2] = flags
	binary.LittleEndian.PutUint16(frame[3:5], conID)
	copy(frame[5:], addr)
	copy(frame[5+len(addr):], payload)
	return frame, nil
}
