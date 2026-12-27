package core

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	socks5Version   = 0x05
	socksAuthNone   = 0x00
	socksAuthUserPass = 0x02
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

	// Handshake and direct-tcpip setup budgets. The connect budget stays
	// below hev's connect-timeout (25 s) so a client never waits for a reply
	// that can no longer be delivered.
	socksHandshakeTimeout = 20 * time.Second
	socksConnectTimeout   = 20 * time.Second

	// Grace period that keeps half-closed streams readable before both sides
	// are torn down. A long tail here pins worker slots on busy sites.
	pipeHalfCloseGrace = 2 * time.Second
)

type socksAuth struct {
	mode     string
	username string
	password string
}

type socksListener struct {
	ln        net.Listener
	auth      socksAuth
	public    bool
	allowHTTP bool
	label     string
}

// socksServer exposes two TCP SOCKS5 listeners: a public/local balancer on
// SocksHost:SocksPort (or Share.Bind:Share.SocksPort with optional auth when
// Hotshare is on) and an internal loopback-only listener for hev-socks5-tunnel
// on HevSocksPort. Keeping hev on its own loopback listener means share auth
// can be enabled or changed live without restarting hev or the clones.
type socksServer struct {
	eng         *Engine
	listeners   []*socksListener
	publicAddr  string
	shareActive bool
	bindErr     string
	udpConn     *net.UDPConn
	sem         chan struct{}

	// Rate limiting for the stale mapped-DNS refusal log.
	staleLogAt      atomic.Int64
	staleSuppressed atomic.Int64

	ctx       context.Context
	wg        sync.WaitGroup
	closeOnce sync.Once
}

func newSocksServer(e *Engine) (*socksServer, error) {
	return newSocksServerWithConfig(e, e.config())
}

func newSocksServerWithConfig(e *Engine, cfg Config) (*socksServer, error) {
	publicHost := cfg.SocksHost
	if publicHost == "" {
		publicHost = "127.0.0.1"
	}
	publicPort := cfg.SocksPort
	publicAuth := socksAuth{mode: "none"}
	shareActive := cfg.Share.Enabled
	publicLabel := "loopback"
	if shareActive {
		publicHost = cfg.Share.Bind
		if publicHost == "" {
			publicHost = "0.0.0.0"
		}
		publicPort = cfg.Share.SocksPort
		if publicPort <= 0 || publicPort > 65535 {
			publicPort = cfg.SocksPort
		}
		publicAuth = socksAuth{
			mode:     normalizeShareAuthMode(cfg.Share.Auth.Mode),
			username: cfg.Share.Auth.Username,
			password: cfg.Share.Auth.Password,
		}
		publicLabel = "shared"
	}

	hevPort := cfg.HevSocksPort
	if hevPort <= 0 || hevPort > 65535 {
		hevPort = cfg.SocksPort + 1
		if hevPort > 65535 {
			hevPort = cfg.SocksPort - 1
		}
	}
	if hevPort == publicPort {
		hevPort++
		if hevPort > 65535 {
			hevPort = cfg.SocksPort - 1
			if hevPort <= 0 {
				hevPort = 1
			}
		}
	}

	var listeners []*socksListener
	openListener := func(host string, port int, auth socksAuth, public, allowHTTP bool, label string) (*socksListener, error) {
		addr := net.JoinHostPort(host, strconv.Itoa(port))
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			return nil, fmt.Errorf("listen %s (%s): %w", addr, label, err)
		}
		return &socksListener{ln: ln, auth: auth, public: public, allowHTTP: allowHTTP, label: label}, nil
	}

	publicLn, err := openListener(publicHost, publicPort, publicAuth, true, shareActive && cfg.Share.HTTPEnabled, publicLabel)
	if err != nil {
		return nil, err
	}
	listeners = append(listeners, publicLn)

	hevLn, err := openListener("127.0.0.1", hevPort, socksAuth{mode: "none"}, false, false, "hev-loopback")
	if err != nil {
		_ = publicLn.ln.Close()
		return nil, err
	}
	listeners = append(listeners, hevLn)

	udpHost := "127.0.0.1"
	if shareActive {
		udpHost = "0.0.0.0"
	}
	udpIP := net.ParseIP(udpHost)
	if udpIP == nil {
		udpIP = net.IPv4(127, 0, 0, 1)
	}
	udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: udpIP})
	if err != nil {
		for _, l := range listeners {
			_ = l.ln.Close()
		}
		return nil, err
	}
	if cfg.RecvBufferKB > 0 {
		_ = udpConn.SetReadBuffer(cfg.recvBufferBytes())
	}
	if cfg.SendBufferKB > 0 {
		_ = udpConn.SetWriteBuffer(cfg.sendBufferBytes())
	}
	max := cfg.MaxConns
	if max <= 0 {
		max = 256
	}
	return &socksServer{
		eng:         e,
		listeners:   listeners,
		publicAddr:  publicLn.ln.Addr().String(),
		shareActive: shareActive,
		udpConn:     udpConn,
		sem:         make(chan struct{}, max),
	}, nil
}

func (s *socksServer) start(ctx context.Context) {
	s.ctx = ctx
	for _, l := range s.listeners {
		s.wg.Add(1)
		go s.acceptLoop(l)
		authMode := l.auth.mode
		if authMode == "" {
			authMode = "none"
		}
		if l.public {
			if s.shareActive {
				proto := "socks5"
				if l.allowHTTP {
					proto = "socks5+http"
				}
				s.eng.logs.infof("socks", "hotshare %s listener on %s (auth=%s, udp relay %s)", proto, l.ln.Addr(), authMode, s.udpConn.LocalAddr())
			} else {
				s.eng.logs.infof("socks", "socks5 balancer listening on %s (udp relay %s, auth=none)", l.ln.Addr(), s.udpConn.LocalAddr())
			}
		} else {
			s.eng.logs.infof("socks", "internal hev SOCKS5 listener on %s (loopback only)", l.ln.Addr())
		}
	}
	s.wg.Add(1)
	go s.udpLoop()
}

func (s *socksServer) close() {
	s.closeOnce.Do(func() {
		for _, l := range s.listeners {
			if l != nil && l.ln != nil {
				_ = l.ln.Close()
			}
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

func (s *socksServer) acceptLoop(l *socksListener) {
	defer s.wg.Done()
	for {
		conn, err := l.ln.Accept()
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
			cfg := s.eng.config()
			_ = tc.SetNoDelay(cfg.TCPNoDelay)
			if cfg.SendBufferKB > 0 {
				_ = tc.SetWriteBuffer(cfg.sendBufferBytes())
			}
			if cfg.RecvBufferKB > 0 {
				_ = tc.SetReadBuffer(cfg.recvBufferBytes())
			}
		}
		// Acquire the worker slot off the accept path: blocking here would
		// stall the listener and, with it, every new SOCKS handshake while
		// the pool is saturated.
		s.wg.Add(1)
		go func(conn net.Conn, l *socksListener) {
			defer s.wg.Done()
			select {
			case s.sem <- struct{}{}:
			case <-s.ctx.Done():
				_ = conn.Close()
				return
			}
			defer func() { <-s.sem }()
			s.handleConn(conn, l)
		}(conn, l)
	}
}

func (s *socksServer) handleConn(conn net.Conn, l *socksListener) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(socksHandshakeTimeout))
	client := conn
	if l.allowHTTP {
		br := bufio.NewReader(conn)
		first, err := br.Peek(1)
		if err != nil {
			return
		}
		buffered := &bufferedConn{Conn: conn, reader: br}
		if first[0] != socks5Version {
			s.handleHTTPProxy(buffered, br, l.auth)
			return
		}
		client = buffered
	}
	if err := s.handshake(client, l.auth); err != nil {
		s.eng.logs.debugf("socks", "client handshake failed on %s listener: %v", l.label, err)
		return
	}
	_ = conn.SetDeadline(time.Time{})
}

// bufferedConn preserves bytes already read into a bufio.Reader before
// handing the connection to the SOCKS5 or HTTP proxy path.
type bufferedConn struct {
	net.Conn
	reader *bufio.Reader
}

func (b *bufferedConn) Read(p []byte) (int, error) {
	return b.reader.Read(p)
}

func (b *bufferedConn) CloseWrite() error {
	if cw, ok := b.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func (s *socksServer) handshake(conn net.Conn, auth socksAuth) error {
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
	if normalizeShareAuthMode(auth.mode) == "userpass" {
		offersUserPass := false
		for _, m := range methods {
			if m == socksAuthUserPass {
				offersUserPass = true
				break
			}
		}
		if !offersUserPass {
			_, _ = conn.Write([]byte{socks5Version, 0xff})
			return errors.New("client did not offer username/password auth")
		}
		if _, err := conn.Write([]byte{socks5Version, socksAuthUserPass}); err != nil {
			return err
		}
		if err := socksUserPassAuth(conn, auth); err != nil {
			return err
		}
	} else {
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

// socksUserPassAuth implements RFC 1929 username/password authentication.
func socksUserPassAuth(conn net.Conn, auth socksAuth) error {
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return err
	}
	if hdr[0] != 0x01 {
		return fmt.Errorf("unsupported socks auth version 0x%02x", hdr[0])
	}
	ulen := int(hdr[1])
	username := make([]byte, ulen)
	if _, err := io.ReadFull(conn, username); err != nil {
		return err
	}
	plenBuf := make([]byte, 1)
	if _, err := io.ReadFull(conn, plenBuf); err != nil {
		return err
	}
	password := make([]byte, int(plenBuf[0]))
	if _, err := io.ReadFull(conn, password); err != nil {
		return err
	}
	userOK := subtle.ConstantTimeCompare(username, []byte(auth.username)) == 1
	passOK := subtle.ConstantTimeCompare(password, []byte(auth.password)) == 1
	if !userOK || !passOK {
		_, _ = conn.Write([]byte{0x01, 0x01})
		return errors.New("socks username/password rejected")
	}
	if _, err := conn.Write([]byte{0x01, 0x00}); err != nil {
		return err
	}
	return nil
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
	cfg := s.eng.config()
	originalTarget := net.JoinHostPort(host, strconv.Itoa(port))
	routedHost, mappingErr := s.eng.resolveMappedDNSTCPHost(cfg, host)
	if mappingErr != nil {
		_ = writeSocksReply(conn, socksRepConnRefused, nil, 0)
		s.eng.logs.warnf("socks", "refused connect to %s: %v", originalTarget, mappingErr)
		return nil
	}
	host = routedHost
	target := net.JoinHostPort(host, strconv.Itoa(port))
	// TCP to the mapped-DNS server address itself is not an application
	// hostname and cannot be routed through the clone.
	if reason, stale := cfg.staleMappedDNSTarget(host); stale {
		_ = writeSocksReply(conn, socksRepConnRefused, nil, 0)
		s.logStaleMapped(originalTarget, reason)
		return nil
	}
	// Negotiation is already done; the dial may legitimately take longer than
	// the handshake budget on a DNS tunnel, so clear the deadline first.
	_ = conn.SetDeadline(time.Time{})
	timeout := socksConnectTimeout
	if seconds := s.eng.config().ConnectTimeoutSec; seconds > 0 {
		timeout = time.Duration(seconds) * time.Second
	}
	ctx, cancel := context.WithTimeout(s.ctx, timeout)
	defer cancel()

	upstream, _, err := s.eng.dialViaAny(ctx, target)
	if err != nil {
		_ = writeSocksReply(conn, socksRepHostUnreach, nil, 0)
		s.eng.logs.warnf("socks", "connect %s failed: %v", originalTarget, err)
		return nil
	}
	defer upstream.Close()

	if err := writeSocksReply(conn, socksRepSuccess, nil, 0); err != nil {
		return err
	}
	// Long-lived streams must not inherit the negotiation deadline.
	_ = conn.SetDeadline(time.Time{})
	pipeConns(conn, upstream)
	return nil
}

// logStaleMapped logs the first refusal and then at most one summary line per
// 30 seconds, because a single stale app can retry dozens of times a second.
func (s *socksServer) logStaleMapped(target, reason string) {
	now := time.Now().UnixNano()
	last := s.staleLogAt.Load()
	if now-last < int64(30*time.Second) || !s.staleLogAt.CompareAndSwap(last, now) {
		s.staleSuppressed.Add(1)
		return
	}
	suppressed := s.staleSuppressed.Swap(0)
	s.eng.logs.warnf("socks", "refused connect to %s: %s (an app is reusing an address from before the last VPN restart; restart that app). %d similar refusals suppressed", target, reason, suppressed)
}

func (s *socksServer) handleUDPAssociate(conn net.Conn) error {
	local, ok := s.udpConn.LocalAddr().(*net.UDPAddr)
	if !ok {
		_ = writeSocksReply(conn, socksRepGeneralFail, nil, 0)
		return errors.New("udp relay has no local address")
	}
	// Use the local address of the accepted TCP connection when possible: for
	// a shared listener bound to 0.0.0.0 this is the real LAN/hotspot IP the
	// client can reach, and for loopback it stays 127.0.0.1.
	ip := local.IP
	if localTCP, ok := conn.LocalAddr().(*net.TCPAddr); ok && localTCP.IP != nil && !localTCP.IP.IsUnspecified() {
		ip = localTCP.IP
	}
	if ip == nil || ip.IsUnspecified() {
		ip = net.IPv4(127, 0, 0, 1)
	}
	// Drop the negotiation deadline before replying: the association lives as
	// long as the TCP control connection.
	_ = conn.SetDeadline(time.Time{})
	if err := writeSocksReply(conn, socksRepSuccess, ip, local.Port); err != nil {
		return err
	}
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
		s.handleUDPPacket(packet, src)
	}
}

func (s *socksServer) handleUDPPacket(packet []byte, client *net.UDPAddr) {
	parsed, err := parseSocksUDPDatagram(packet)
	if err != nil {
		s.eng.logs.debugf("socks", "bad udp datagram: %v", err)
		return
	}
	cfg := s.eng.config()
	var replyAlias net.IP
	parsed, replyAlias, err = s.eng.resolveMappedUDPDestination(cfg, parsed)
	if err != nil {
		s.eng.logs.warnf("socks", "udp destination rejected: %v", err)
		return
	}
	ctx, cancel := context.WithTimeout(s.ctx, 6*time.Second)
	defer cancel()
	dst, err := resolveUDPDestination(ctx, parsed, func(ctx context.Context, host string) ([]net.IP, error) {
		return lookupHost(ctx, s.eng.udpResolver(), host)
	})
	if err != nil {
		s.eng.logs.debugf("socks", "udp destination %s:%d failed: %v", parsed.host, parsed.port, err)
		return
	}
	if mappedDNSPoolContains(cfg, dst.IP) {
		s.eng.logs.warnf("socks", "udp hostname %s resolved to synthetic mapped-dns address %s; refusing recursive synthetic routing", parsed.host, dst.IP)
		return
	}
	if err := s.eng.udpgwSend(dst, parsed.payload, client, replyAlias); err != nil {
		s.eng.logs.debugf("socks", "udp %s failed: %v", dst.String(), err)
	}
}

func (e *Engine) resolveMappedUDPDestination(cfg Config, parsed socksUDPDatagram) (socksUDPDatagram, net.IP, error) {
	if parsed.ip == nil || !mappedDNSPoolContains(cfg, parsed.ip) {
		return parsed, nil, nil
	}
	host, ok := e.mappedDNSHost(parsed.ip)
	if !ok {
		e.noteMappedDNSMiss(parsed.ip)
		return parsed, nil, fmt.Errorf("%w for %s", errMappedDNSMetadataUnavailable, parsed.ip)
	}
	alias := append(net.IP(nil), parsed.ip.To4()...)
	parsed.host = host
	parsed.ip = nil
	return parsed, alias, nil
}

func resolveUDPDestination(
	ctx context.Context,
	parsed socksUDPDatagram,
	lookup func(context.Context, string) ([]net.IP, error),
) (*net.UDPAddr, error) {
	if parsed.ip != nil {
		return &net.UDPAddr{IP: append(net.IP(nil), parsed.ip...), Port: parsed.port}, nil
	}
	host := strings.TrimSpace(parsed.host)
	if host == "" {
		return nil, errors.New("empty destination hostname")
	}
	ips, err := lookup(ctx, host)
	if err != nil {
		return nil, err
	}
	for _, ip := range ips {
		if ip.To16() != nil {
			return &net.UDPAddr{IP: append(net.IP(nil), ip...), Port: parsed.port}, nil
		}
	}
	return nil, fmt.Errorf("no addresses for %s", host)
}

// deliverUDP wraps a gateway reply and routes it to the SOCKS client that
// owns the flow. hev keeps one UDP association per flow, so the reply must go
// back to that exact socket, never to "the last client that sent something".
func (s *socksServer) deliverUDP(src *net.UDPAddr, payload []byte, client *net.UDPAddr) {
	if client == nil {
		s.eng.logs.debugf("socks", "udp reply from %s dropped: no owner", src.String())
		return
	}
	packet := buildSocksUDPDatagram(src, payload)
	if _, err := s.udpConn.WriteToUDP(packet, client); err != nil {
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
	case <-time.After(pipeHalfCloseGrace):
	}
	_ = a.Close()
	_ = b.Close()
}
