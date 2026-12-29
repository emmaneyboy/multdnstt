package core

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"testing"
	"time"
)

func TestUDPGWFramePreservesQUICDestinationAndPayload(t *testing.T) {
	dst := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	quicPayload := []byte{0xc0, 0x01, 0x02, 0x03}
	frame, err := encodeUDPGWFrame(dst, quicPayload, 7, 0)
	if err != nil {
		t.Fatalf("encodeUDPGWFrame: %v", err)
	}
	if got := int(binary.LittleEndian.Uint16(frame[:2])); got != len(frame)-2 {
		t.Fatalf("declared frame size = %d, want %d", got, len(frame)-2)
	}
	if got := binary.LittleEndian.Uint16(frame[3:5]); got != 7 {
		t.Fatalf("connection ID = %d, want 7", got)
	}
	if got := net.IP(frame[5:9]).String(); got != "203.0.113.8" {
		t.Fatalf("destination IP = %s, want 203.0.113.8", got)
	}
	if got := binary.BigEndian.Uint16(frame[9:11]); got != 443 {
		t.Fatalf("destination port = %d, want 443", got)
	}
	if !bytes.Equal(frame[11:], quicPayload) {
		t.Fatalf("payload = %x, want %x", frame[11:], quicPayload)
	}
}

func TestUDPGWFramePreservesIPv6Destination(t *testing.T) {
	dst := &net.UDPAddr{IP: net.ParseIP("2001:db8::8"), Port: 443}
	frame, err := encodeUDPGWFrame(dst, []byte{0xc0}, 9, 0)
	if err != nil {
		t.Fatalf("encodeUDPGWFrame: %v", err)
	}
	if frame[2]&udpgwFlagIPv6 == 0 {
		t.Fatal("IPv6 flag is not set")
	}
	if got := net.IP(frame[5:21]).String(); got != "2001:db8::8" {
		t.Fatalf("destination IP = %s, want 2001:db8::8", got)
	}
	if got := binary.BigEndian.Uint16(frame[21:23]); got != 443 {
		t.Fatalf("destination port = %d, want 443", got)
	}
}

func TestUDPGWConnectionIDsKeepUDPAssociationsIndependent(t *testing.T) {
	s := &udpgwSession{
		conIDs: make(map[string]uint16),
		owners: make(map[uint16]udpgwOwner),
	}
	dst := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	clients := []*net.UDPAddr{
		{IP: net.ParseIP("127.0.0.1"), Port: 10001},
		{IP: net.ParseIP("127.0.0.1"), Port: 10002},
	}
	var ids [2]uint16
	for i, client := range clients {
		id, err := s.conIDFor(dst, client, nil)
		if err != nil {
			t.Fatalf("conIDFor: %v", err)
		}
		ids[i] = id
	}
	if ids[0] == ids[1] {
		t.Fatalf("independent UDP associations share connection ID %d", ids[0])
	}
	for i, id := range ids {
		if got := s.ownerFor(id); got == nil || got.client.String() != clients[i].String() {
			t.Fatalf("owner for ID %d = %v, want %s", id, got, clients[i])
		}
	}
	if got := s.ownerFor(0xffff); got != nil {
		t.Fatalf("unknown connection ID fell back to owner %s", got.client)
	}
}

func TestUDPGWConnectionIDExpiresAndCanBeReused(t *testing.T) {
	s := &udpgwSession{
		conIDs: make(map[string]uint16),
		owners: make(map[uint16]udpgwOwner),
	}
	dst := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	client := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 10001}
	id, err := s.conIDFor(dst, client, nil)
	if err != nil {
		t.Fatalf("conIDFor: %v", err)
	}
	s.mu.Lock()
	owner := s.owners[id]
	owner.lastSeen = time.Now().Add(-udpgwAssociationIdleTimeout - time.Second)
	s.owners[id] = owner
	s.mu.Unlock()
	if got := s.ownerFor(id); got != nil {
		t.Fatalf("expired connection ID still has owner %s", got.client)
	}
	newID, err := s.conIDFor(dst, client, nil)
	if err != nil {
		t.Fatalf("conIDFor after expiration: %v", err)
	}
	if _, ok := s.owners[newID]; !ok {
		t.Fatal("new association was not recorded")
	}
}

func TestUDPGWConnectionIDsAreUniqueConcurrently(t *testing.T) {
	s := &udpgwSession{
		conIDs: make(map[string]uint16),
		owners: make(map[uint16]udpgwOwner),
	}
	const count = 128
	ids := make(chan uint16, count)
	var wg sync.WaitGroup
	for i := 0; i < count; i++ {
		wg.Add(1)
		go func(port int) {
			defer wg.Done()
			client := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 10000 + port}
			id, err := s.conIDFor(&net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, client, nil)
			if err != nil {
				t.Errorf("conIDFor: %v", err)
				return
			}
			ids <- id
		}(i)
	}
	wg.Wait()
	close(ids)
	seen := make(map[uint16]bool, count)
	for id := range ids {
		if seen[id] {
			t.Fatalf("duplicate connection ID %d", id)
		}
		seen[id] = true
	}
	if len(seen) != count {
		t.Fatalf("allocated %d unique IDs, want %d", len(seen), count)
	}
}

func TestUDPGWCapabilityRequiresRecentMatchingReply(t *testing.T) {
	eng := &Engine{clones: make(map[string]*clone), logs: newLogRing(8, "debug")}
	mgr := &udpgwManager{
		eng:         eng,
		cloneHealth: map[string]udpgwCloneHealth{"clone": {state: "checking"}},
	}
	owner := &udpgwOwner{
		client:       &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 10001},
		expectedAddr: "203.0.113.8:443",
		lastSent:     time.Now(),
	}

	mgr.handleReply("clone", &net.UDPAddr{IP: net.ParseIP("203.0.113.9"), Port: 443}, []byte("spoof"), owner)
	if state, _, _ := mgr.cloneHealthSnapshot("clone"); state != "checking" {
		t.Fatalf("state after mismatched source = %q, want checking", state)
	}
	staleOwner := *owner
	staleOwner.lastSent = time.Now().Add(-udpgwAssociationIdleTimeout - time.Second)
	mgr.handleReply("clone", &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, []byte("stale"), &staleOwner)
	if state, _, _ := mgr.cloneHealthSnapshot("clone"); state != "checking" {
		t.Fatalf("state after stale reply = %q, want checking", state)
	}

	mgr.handleReply("clone", &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, []byte("reply"), owner)
	if state, _, verifiedAt := mgr.cloneHealthSnapshot("clone"); state != "healthy" || verifiedAt == 0 {
		t.Fatalf("state after matching reply = %q (verified at %d), want healthy and verified", state, verifiedAt)
	}
}

func TestUDPGWSelectionDoesNotRemoveUnverifiedClonesFromTCP(t *testing.T) {
	eng := &Engine{cfg: Config{Strategy: StrategyRoundRobin}, clones: make(map[string]*clone), order: []string{"verified", "unknown"}}
	for _, id := range eng.order {
		eng.clones[id] = &clone{
			engine: eng,
			cfg:    CloneConfig{ID: id, Name: id, Enabled: true, Weight: 1},
			state:  StateHealthy,
			sess:   &cloneSession{},
		}
	}
	mgr := &udpgwManager{
		eng: eng,
		cloneHealth: map[string]udpgwCloneHealth{
			"verified": {state: "healthy"},
			"unknown":  {state: "unknown"},
		},
	}
	candidates := mgr.udpCandidates(nil, true)
	if len(candidates) != 1 || candidates[0].cfg.ID != "verified" {
		t.Fatalf("verified UDP candidates = %v, want only verified clone", candidates)
	}
	if got := eng.pickClone(nil); got == nil {
		t.Fatal("unverified UDP capability incorrectly removed clones from ordinary TCP balancing")
	}
}

func TestSOCKSUDPResponseReturnsToOwningClient(t *testing.T) {
	relay, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen relay: %v", err)
	}
	defer relay.Close()
	clientSocket, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen client: %v", err)
	}
	defer clientSocket.Close()

	server := &socksServer{udpConn: relay}
	src := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	payload := []byte{0x01, 0x02, 0x03}
	server.deliverUDP(src, payload, clientSocket.LocalAddr().(*net.UDPAddr))

	if err := clientSocket.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
		t.Fatalf("set read deadline: %v", err)
	}
	buf := make([]byte, 128)
	n, _, err := clientSocket.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read returned datagram: %v", err)
	}
	reply, err := parseSocksUDPDatagram(buf[:n])
	if err != nil {
		t.Fatalf("parse returned datagram: %v", err)
	}
	if reply.ip.String() != src.IP.String() || reply.port != src.Port {
		t.Fatalf("reply source = %s:%d, want %s:%d", reply.ip, reply.port, src.IP, src.Port)
	}
	if !bytes.Equal(reply.payload, payload) {
		t.Fatalf("reply payload = %x, want %x", reply.payload, payload)
	}
}

func TestUDPGWReplyUsesMappedDNSAlias(t *testing.T) {
	relay, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen relay: %v", err)
	}
	defer relay.Close()
	clientSocket, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen client: %v", err)
	}
	defer clientSocket.Close()

	eng := &Engine{
		clones: make(map[string]*clone),
		socks:  &socksServer{udpConn: relay},
		logs:   newLogRing(8, "debug"),
	}
	mgr := newUDPGWManager(eng)
	payload := []byte{0x01, 0x02, 0x03}
	owner := &udpgwOwner{
		client:       clientSocket.LocalAddr().(*net.UDPAddr),
		expectedAddr: "203.0.113.8:443",
		replyAlias:   net.ParseIP("100.64.0.9").To4(),
		lastSent:     time.Now(),
	}
	mgr.handleReply("clone", &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, payload, owner)

	if err := clientSocket.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
		t.Fatalf("set read deadline: %v", err)
	}
	buf := make([]byte, 128)
	n, _, err := clientSocket.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read returned datagram: %v", err)
	}
	reply, err := parseSocksUDPDatagram(buf[:n])
	if err != nil {
		t.Fatalf("parse returned datagram: %v", err)
	}
	if reply.ip.String() != "100.64.0.9" || reply.port != 443 {
		t.Fatalf("reply source = %s:%d, want 100.64.0.9:443", reply.ip, reply.port)
	}
	if !bytes.Equal(reply.payload, payload) {
		t.Fatalf("reply payload = %x, want %x", reply.payload, payload)
	}
	if state, _, verifiedAt := mgr.cloneHealthSnapshot("clone"); state != "healthy" || verifiedAt == 0 {
		t.Fatalf("state after alias reply = %q (verified at %d), want healthy and verified", state, verifiedAt)
	}
}

func TestUDPGWReadReplyUsesConnectionIDOwner(t *testing.T) {
	serverConn, clientConn := net.Pipe()
	defer serverConn.Close()
	defer clientConn.Close()
	relay, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen relay: %v", err)
	}
	defer relay.Close()
	clientSocket, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen client: %v", err)
	}
	defer clientSocket.Close()

	server := &socksServer{udpConn: relay}
	eng := &Engine{
		clones: make(map[string]*clone),
		socks:  server,
		logs:   newLogRing(8, "debug"),
	}
	mgr := newUDPGWManager(eng)
	s := newUDPGWSession(mgr, &clone{cfg: CloneConfig{ID: "clone"}}, clientConn)
	clientAddr := clientSocket.LocalAddr().(*net.UDPAddr)
	s.start()
	dst := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	requestPayload := []byte{0xc0, 0x01, 0x02}
	responsePayload := []byte{0x01, 0x02, 0x03}
	serverDone := make(chan error, 1)
	go func() {
		header := make([]byte, 2)
		if _, err := io.ReadFull(serverConn, header); err != nil {
			serverDone <- err
			return
		}
		frame := make([]byte, int(binary.LittleEndian.Uint16(header)))
		if _, err := io.ReadFull(serverConn, frame); err != nil {
			serverDone <- err
			return
		}
		if len(frame) < 3 {
			serverDone <- errors.New("short UDPGW request frame")
			return
		}
		conID := binary.LittleEndian.Uint16(frame[1:3])
		reply, err := encodeUDPGWFrame(dst, responsePayload, conID, 0)
		if err == nil {
			_, err = serverConn.Write(reply)
		}
		serverDone <- err
	}()
	if err := s.send(dst, requestPayload, clientAddr, nil); err != nil {
		t.Fatalf("send UDPGW request: %v", err)
	}

	if err := clientSocket.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
		t.Fatalf("set read deadline: %v", err)
	}
	buf := make([]byte, 128)
	n, _, err := clientSocket.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read returned datagram: %v", err)
	}
	if err := <-serverDone; err != nil {
		t.Fatalf("mock UDPGW exchange: %v", err)
	}
	reply, err := parseSocksUDPDatagram(buf[:n])
	if err != nil {
		t.Fatalf("parse returned datagram: %v", err)
	}
	if reply.ip.String() != "203.0.113.8" || reply.port != 443 {
		t.Fatalf("reply source = %s:%d, want 203.0.113.8:443", reply.ip, reply.port)
	}
	if !bytes.Equal(reply.payload, responsePayload) {
		t.Fatalf("reply payload = %x, want %x", reply.payload, responsePayload)
	}
}

func TestUDPGWProbeFailuresDegradeStaleHealthyClone(t *testing.T) {
	eng := &Engine{clones: make(map[string]*clone), logs: newLogRing(8, "debug")}
	a, b := net.Pipe()
	defer b.Close()
	s := &udpgwSession{conn: a, cloneID: "clone"}
	mgr := &udpgwManager{
		eng:         eng,
		pinned:      "clone",
		sessions:    map[string]*udpgwSession{"clone": s},
		cloneHealth: map[string]udpgwCloneHealth{"clone": {state: "healthy"}},
	}

	mgr.finishProbe("clone", s, false)
	if state, _, _ := mgr.cloneHealthSnapshot("clone"); state != "healthy" {
		t.Fatalf("state after one lost probe = %q, want healthy", state)
	}
	mgr.finishProbe("clone", s, false)
	if state, _, _ := mgr.cloneHealthSnapshot("clone"); state != "degraded" {
		t.Fatalf("state after two lost probes = %q, want degraded", state)
	}
	if mgr.pinned != "" {
		t.Fatalf("pinned = %q, want unpinned", mgr.pinned)
	}
}

func TestUDPGWCloneDownClearsVerification(t *testing.T) {
	mgr := &udpgwManager{
		cloneHealth: map[string]udpgwCloneHealth{"clone": {state: "healthy", verifiedAt: time.Now()}},
	}
	mgr.onCloneDown("clone")
	if state, _, verifiedAt := mgr.cloneHealthSnapshot("clone"); state != "unknown" || verifiedAt != 0 {
		t.Fatalf("state after clone down = %q (%d), want unknown", state, verifiedAt)
	}
}
