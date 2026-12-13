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

const (
	socks5Version   = 0x05
	socksAuthNone   = 0x00
	socksCmdConnect = 0x01
	socksCmdUDPAsso = 0x03
	socksAtypIPv4   = 0x01
	socksAtypDomain = 0x03
	socksAtypIPv6   = 0x04

	socksRepSuccess       = 0x00
	socksRepGeneralFail   = 0x01
	socksRepHostUnreach   = 0x04
	socksRepConnRefused   = 0x05
	socksRepCmdNotSupport = 0x07
)

// socksServer is the local balancer that hev-socks5-tunnel connects to.
// It exposes both CONNECT (TCP) and UDP ASSOCIATE (UDP over the pinned
// udpgw clone), bound to 127.0.0.1 only.
type socksServer struct {
	eng     *Engine
	ln      net.Listener
	udpConn *net.UDPConn
	sem     chan struct{}

	ctx       context.Context
	wg        sync.WaitGroup
	closeOnce sync.Once
	udpClient atomic.Value // string
}

func newSocksServer(e *Engine) (*socksServer, error) {
	cfg := e.config()
	host := cfg.SocksHost
	if host == "" {
		host = "127.0.0.1"
	}
	ln, err := net.Listen("tcp", net.JoinHostPort(host, strconv.Itoa(cfg.SocksPort)))
	if err != nil {
		return nil, err
	}
	udpIP := net.ParseIP(host)
	if udpIP == nil {
		udpIP = net.IPv4(127, 0, 0, 1)
	}
	udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: udpIP})
	if err != nil {
		_ = ln.Close()
		return nil, err
	}
	max := cfg.MaxConns
	if max <= 0 {
		max = 256
	}
	return &socksServer{eng: e, ln: ln, udpConn: udpConn, sem: make(chan struct{}, max)}, nil
}

func (s *socksServer) start(ctx context.Context) {
	s.ctx = ctx
	s.wg.Add(2)
	go s.acceptLoop()
	go s.udpLoop()
	s.eng.logs.infof("socks", "socks5 balancer listening on %s (udp relay %s)", s.ln.Addr(), s.udpConn.LocalAddr())
}

func (s *socksServer) close() {
	s.closeOnce.Do(func() {
		if s.ln != nil {
			_ = s.ln.Close()
		}
		if s.udpConn != nil {
			_ = s.udpConn.Close()
		}
	})
	done := make(chan struct{})
	go func() {
		s.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(4 * time.Second):
	}
}

func (s *socksServer) acceptLoop() {
	defer s.wg.Done()
	for {
		conn, err := s.ln.Accept()
		if err != nil {
			if s.ctx != nil && s.ctx.Err() != nil {
				return
			}
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if tc, ok := conn.(*net.TCPConn); ok {
			_ = tc.SetNoDelay(true)
		}
		select {
		case s.sem <- struct{}{}:
		case <-s.ctx.Done():
			_ = conn.Close()
			return
		}
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer func() { <-s.sem }()
			s.handleConn(conn)
		}()
	}
}

func (s *socksServer) handleConn(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(20 * time.Second))
	if err := s.handshake(conn); err != nil {
		s.eng.logs.debugf("socks", "client handshake failed: %v", err)
		return
	}
	_ = conn.SetDeadline(time.Time{})
}

func (s *socksServer) handshake(conn net.Conn) error {
	head := make([]byte, 2)
	if _, err := io.ReadFull(conn, head); err != nil {
		return err
	}
	if head[0] != socks5Version {
		return fmt.Errorf("unsupported socks version 0x%02x", head[0])
	}
	methods := make([]byte, int(head[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return err
	}
	noAuth := false
	for _, m := range methods {
		if m == socksAuthNone {
			noAuth = true
			break
		}
	}
	if !noAuth {
		_, _ = conn.Write([]byte{socks5Version, 0xff})
		return errors.New("client did not offer no-auth")
	}
	if _, err := conn.Write([]byte{socks5Version, socksAuthNone}); err != nil {
		return err
	}

	req, err := readSocksRequest(conn)
	if err != nil {
		return err
	}
	switch req.cmd {
	case socksCmdConnect:
		return s.handleConnect(conn, req.host, req.port)
	case socksCmdUDPAsso:
		return s.handleUDPAssociate(conn)
	default:
		_ = writeSocksReply(conn, socksRepCmdNotSupport, nil, 0)
		return fmt.Errorf("unsupported socks command 0x%02x", req.cmd)
	}
}

type socksRequest struct {
	cmd  byte
	host string
	port int
}

func readSocksRequest(r io.Reader) (socksRequest, error) {
	var req socksRequest
	hdr := make([]byte, 4)
	if _, err := io.ReadFull(r, hdr); err != nil {
		return req, err
	}
	if hdr[0] != socks5Version {
		return req, errors.New("bad request version")
	}
	req.cmd = hdr[1]
	switch hdr[3] {
	case socksAtypIPv4:
		buf := make([]byte, 4)
		if _, err := io.ReadFull(r, buf); err != nil {
			return req, err
		}
		req.host = net.IP(buf).String()
	case socksAtypIPv6:
		buf := make([]byte, 16)
		if _, err := io.ReadFull(r, buf); err != nil {
			return req, err
		}
		req.host = net.IP(buf).String()
	case socksAtypDomain:
		l := make([]byte, 1)
		if _, err := io.ReadFull(r, l); err != nil {
			return req, err
		}
		buf := make([]byte, int(l[0]))
		if _, err := io.ReadFull(r, buf); err != nil {
			return req, err
		}
		req.host = string(buf)
	default:
		return req, errors.New("unsupported address type")
	}
	p := make([]byte, 2)
	if _, err := io.ReadFull(r, p); err != nil {
		return req, err
	}
	req.port = int(binary.BigEndian.Uint16(p))
	return req, nil
}

func writeSocksReply(w io.Writer, rep byte, ip net.IP, port int) error {
	buf := make([]byte, 0, 22)
	buf = append(buf, socks5Version, rep, 0x00)
	if ip4 := ip.To4(); ip4 != nil {
		buf = append(buf, socksAtypIPv4)
		buf = append(buf, ip4...)
	} else if ip16 := ip.To16(); ip16 != nil {
		buf = append(buf, socksAtypIPv6)
		buf = append(buf, ip16...)
	} else {
		buf = append(buf, socksAtypIPv4, 0, 0, 0, 0)
	}
	buf = append(buf, byte(port>>8), byte(port))
	_, err := w.Write(buf)
	return err
}

func (s *socksServer) handleConnect(conn net.Conn, host string, port int) error {
	target := net.JoinHostPort(host, strconv.Itoa(port))
	ctx, cancel := context.WithTimeout(s.ctx, 45*time.Second)
	defer cancel()

	upstream, _, err := s.eng.dialViaAny(ctx, target)
	if err != nil {
		_ = writeSocksReply(conn, socksRepHostUnreach, nil, 0)
		s.eng.logs.warnf("socks", "connect %s failed: %v", target, err)
		return nil
	}
	defer upstream.Close()

	if err := writeSocksReply(conn, socksRepSuccess, nil, 0); err != nil {
		return err
	}
	// The handshake deadline only protects negotiation; long-lived streams
	// must not inherit it.
	_ = conn.SetDeadline(time.Time{})
	pipeConns(conn, upstream)
	return nil
}

func (s *socksServer) handleUDPAssociate(conn net.Conn) error {
	local, ok := s.udpConn.LocalAddr().(*net.UDPAddr)
	if !ok {
		_ = writeSocksReply(conn, socksRepGeneralFail, nil, 0)
		return errors.New("udp relay has no local address")
	}
	ip := local.IP
	if ip == nil || ip.IsUnspecified() {
		ip = net.IPv4(127, 0, 0, 1)
	}
	if err := writeSocksReply(conn, socksRepSuccess, ip, local.Port); err != nil {
		return err
	}
	// The association lives as long as the TCP control connection; drop the
	// short negotiation deadline first.
	_ = conn.SetDeadline(time.Time{})
	_, _ = io.Copy(io.Discard, conn)
	return nil
}

func (s *socksServer) udpLoop() {
	defer s.wg.Done()
	buf := make([]byte, 65535)
	for {
		n, src, err := s.udpConn.ReadFromUDP(buf)
		if err != nil {
			if s.ctx != nil && s.ctx.Err() != nil {
				return
			}
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if n <= 0 {
			continue
		}
		packet := make([]byte, n)
		copy(packet, buf[:n])
		s.udpClient.Store(src.String())
		s.handleUDPPacket(packet)
	}
}

func (s *socksServer) handleUDPPacket(packet []byte) {
	parsed, err := parseSocksUDPDatagram(packet)
	if err != nil {
		s.eng.logs.debugf("socks", "bad udp datagram: %v", err)
		return
	}
	ip := parsed.ip
	if ip == nil {
		ctx, cancel := context.WithTimeout(s.ctx, 6*time.Second)
		ips, lerr := lookupHost(ctx, s.eng.udpResolver(), parsed.host)
		cancel()
		if lerr != nil {
			s.eng.logs.debugf("socks", "udp resolve %s failed: %v", parsed.host, lerr)
			return
		}
		ip = ips[0]
	}
	dst := &net.UDPAddr{IP: ip, Port: parsed.port}
	if err := s.eng.udpgwSend(dst, parsed.payload); err != nil {
		s.eng.logs.debugf("socks", "udp %s failed: %v", dst.String(), err)
	}
}

// deliverUDP wraps a UDP payload returned by the pinned udpgw clone into a
// SOCKS5 UDP datagram and sends it back to the last active client.
func (s *socksServer) deliverUDP(src *net.UDPAddr, payload []byte) {
	client, _ := s.udpClient.Load().(string)
	if client == "" {
		return
	}
	addr, err := net.ResolveUDPAddr("udp", client)
	if err != nil {
		return
	}
	packet := buildSocksUDPDatagram(src, payload)
	if _, err := s.udpConn.WriteToUDP(packet, addr); err != nil {
		s.eng.logs.debugf("socks", "udp reply to client failed: %v", err)
	}
}

type socksUDPDatagram struct {
	host    string
	ip      net.IP
	port    int
	payload []byte
}

func parseSocksUDPDatagram(packet []byte) (socksUDPDatagram, error) {
	var out socksUDPDatagram
	if len(packet) < 4 {
		return out, errors.New("short datagram")
	}
	if packet[0] != 0 || packet[1] != 0 {
		return out, errors.New("invalid reserved bytes")
	}
	if packet[2] != 0 {
		return out, errors.New("fragmented datagrams are not supported")
	}
	off := 3
	switch packet[off] {
	case socksAtypIPv4:
		off++
		if len(packet) < off+6 {
			return out, errors.New("short ipv4 address")
		}
		out.ip = net.IP(append([]byte(nil), packet[off:off+4]...))
		off += 4
	case socksAtypIPv6:
		off++
		if len(packet) < off+18 {
			return out, errors.New("short ipv6 address")
		}
		out.ip = net.IP(append([]byte(nil), packet[off:off+16]...))
		off += 16
	case socksAtypDomain:
		off++
		if len(packet) < off+1 {
			return out, errors.New("short domain length")
		}
		n := int(packet[off])
		off++
		if len(packet) < off+n+2 {
			return out, errors.New("short domain")
		}
		out.host = string(packet[off : off+n])
		off += n
	default:
		return out, errors.New("unsupported address type")
	}
	out.port = int(binary.BigEndian.Uint16(packet[off : off+2]))
	off += 2
	out.payload = packet[off:]
	return out, nil
}

func buildSocksUDPDatagram(dst *net.UDPAddr, payload []byte) []byte {
	buf := make([]byte, 0, len(payload)+22)
	buf = append(buf, 0, 0, 0)
	if ip4 := dst.IP.To4(); ip4 != nil {
		buf = append(buf, socksAtypIPv4)
		buf = append(buf, ip4...)
	} else if ip16 := dst.IP.To16(); ip16 != nil {
		buf = append(buf, socksAtypIPv6)
		buf = append(buf, ip16...)
	} else {
		buf = append(buf, socksAtypIPv4, 0, 0, 0, 0)
	}
	buf = append(buf, byte(dst.Port>>8), byte(dst.Port))
	buf = append(buf, payload...)
	return buf
}

// pipeConns copies in both directions and always unblocks both sides when
// either direction ends, avoiding leaked goroutines and descriptors. A short
// grace period preserves half-close semantics for request/response protocols.
func pipeConns(a, b net.Conn) {
	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(b, a)
		if cw, ok := b.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(a, b)
		if cw, ok := a.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		done <- struct{}{}
	}()
	<-done
	select {
	case <-done:
	case <-time.After(10 * time.Second):
	}
	_ = a.Close()
	_ = b.Close()
}
