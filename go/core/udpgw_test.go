package core

import (
	"bytes"
	"encoding/binary"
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
		id, err := s.conIDFor(dst, client)
		if err != nil {
			t.Fatalf("conIDFor: %v", err)
		}
		ids[i] = id
	}
	if ids[0] == ids[1] {
		t.Fatalf("independent UDP associations share connection ID %d", ids[0])
	}
	for i, id := range ids {
		if got := s.ownerFor(id); got == nil || got.String() != clients[i].String() {
			t.Fatalf("owner for ID %d = %v, want %s", id, got, clients[i])
		}
	}
	if got := s.ownerFor(0xffff); got != nil {
		t.Fatalf("unknown connection ID fell back to owner %s", got)
	}
}

func TestUDPGWConnectionIDExpiresAndCanBeReused(t *testing.T) {
	s := &udpgwSession{
		conIDs: make(map[string]uint16),
		owners: make(map[uint16]udpgwOwner),
	}
	dst := &net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}
	client := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 10001}
	id, err := s.conIDFor(dst, client)
	if err != nil {
		t.Fatalf("conIDFor: %v", err)
	}
	s.mu.Lock()
	owner := s.owners[id]
	owner.lastSeen = time.Now().Add(-udpgwAssociationIdleTimeout - time.Second)
	s.owners[id] = owner
	s.mu.Unlock()
	if got := s.ownerFor(id); got != nil {
		t.Fatalf("expired connection ID still has owner %s", got)
	}
	newID, err := s.conIDFor(dst, client)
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
			id, err := s.conIDFor(&net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, client)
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
	id, err := s.conIDFor(&net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443}, clientAddr)
	if err != nil {
		t.Fatalf("conIDFor: %v", err)
	}
	s.start()
	payload := []byte{0x01, 0x02, 0x03}
	frame, err := encodeUDPGWFrame(
		&net.UDPAddr{IP: net.ParseIP("203.0.113.8"), Port: 443},
		payload,
		id,
		0,
	)
	if err != nil {
		t.Fatalf("encode reply: %v", err)
	}
	writeDone := make(chan error, 1)
	go func() {
		_, err := serverConn.Write(frame)
		writeDone <- err
	}()

	if err := clientSocket.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
		t.Fatalf("set read deadline: %v", err)
	}
	buf := make([]byte, 128)
	n, _, err := clientSocket.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read returned datagram: %v", err)
	}
	if err := <-writeDone; err != nil {
		t.Fatalf("write udpgw reply: %v", err)
	}
	reply, err := parseSocksUDPDatagram(buf[:n])
	if err != nil {
		t.Fatalf("parse returned datagram: %v", err)
	}
	if reply.ip.String() != "203.0.113.8" || reply.port != 443 {
		t.Fatalf("reply source = %s:%d, want 203.0.113.8:443", reply.ip, reply.port)
	}
	if !bytes.Equal(reply.payload, payload) {
		t.Fatalf("reply payload = %x, want %x", reply.payload, payload)
	}
}
