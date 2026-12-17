package core

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

// handleHTTPProxy serves HTTP proxy requests on the same shared listener used
// for SOCKS5. It supports CONNECT tunnels (HTTPS/WebSocket/etc.) and ordinary
// absolute-URI HTTP requests, forwarding both through the existing clone
// balancer and SSH direct-tcpip channels. UDP is only available through SOCKS5.
func (s *socksServer) handleHTTPProxy(conn net.Conn, br *bufio.Reader, auth socksAuth) {
	req, err := http.ReadRequest(br)
	if err != nil {
		s.eng.logs.debugf("http", "bad proxy request: %v", err)
		_ = writeHTTPProxyStatus(conn, http.StatusBadRequest, "")
		return
	}
	if normalizeShareAuthMode(auth.mode) == "userpass" {
		if !checkHTTPProxyAuth(req, auth) {
			s.eng.logs.debugf("http", "proxy authentication rejected")
			_ = writeHTTPProxyStatus(
				conn,
				http.StatusProxyAuthRequired,
				"Proxy-Authenticate: Basic realm=\"multdnstt\"\r\n",
			)
			return
		}
	}
	// Never forward proxy credentials to the destination.
	req.Header.Del("Proxy-Authorization")
	req.Header.Del("Proxy-Connection")
	_ = conn.SetDeadline(time.Time{})

	cfg := s.eng.config()
	timeout := 20 * time.Second
	if cfg.ConnectTimeoutSec > 0 {
		timeout = time.Duration(cfg.ConnectTimeoutSec) * time.Second
	}
	parent := s.ctx
	if parent == nil {
		parent = context.Background()
	}
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()

	if strings.EqualFold(req.Method, http.MethodConnect) {
		target := strings.TrimSpace(req.Host)
		if target == "" && req.URL != nil {
			target = strings.TrimSpace(req.URL.Host)
		}
		target = ensureHostPort(target, "443")
		if target == "" {
			_ = writeHTTPProxyStatus(conn, http.StatusBadRequest, "")
			return
		}
		upstream, _, err := s.eng.dialViaAny(ctx, target)
		if err != nil {
			s.eng.logs.debugf("http", "CONNECT %s failed: %v", target, err)
			_ = writeHTTPProxyStatus(conn, http.StatusBadGateway, "")
			return
		}
		defer upstream.Close()
		if _, err := io.WriteString(conn, "HTTP/1.1 200 Connection Established\r\nProxy-Agent: multdnstt\r\n\r\n"); err != nil {
			return
		}
		_ = conn.SetDeadline(time.Time{})
		pipeConns(conn, upstream)
		return
	}

	if req.URL == nil {
		_ = writeHTTPProxyStatus(conn, http.StatusBadRequest, "")
		return
	}
	targetHost := strings.TrimSpace(req.URL.Host)
	if targetHost == "" {
		targetHost = strings.TrimSpace(req.Host)
	}
	defaultPort := "80"
	if strings.EqualFold(req.URL.Scheme, "https") {
		defaultPort = "443"
	}
	target := ensureHostPort(targetHost, defaultPort)
	if target == "" {
		_ = writeHTTPProxyStatus(conn, http.StatusBadRequest, "")
		return
	}
	upstream, _, err := s.eng.dialViaAny(ctx, target)
	if err != nil {
		s.eng.logs.debugf("http", "%s %s failed: %v", req.Method, target, err)
		_ = writeHTTPProxyStatus(conn, http.StatusBadGateway, "")
		return
	}
	defer upstream.Close()

	// Convert the absolute-form proxy request to an origin-form request for
	// the destination and force a single request/response per client stream.
	req.RequestURI = ""
	req.Close = true
	req.Header.Set("Connection", "close")
	if err := req.Write(upstream); err != nil {
		s.eng.logs.debugf("http", "forward request to %s failed: %v", target, err)
		_ = writeHTTPProxyStatus(conn, http.StatusBadGateway, "")
		return
	}
	resp, err := http.ReadResponse(bufio.NewReader(upstream), req)
	if err != nil {
		s.eng.logs.debugf("http", "read response from %s failed: %v", target, err)
		_ = writeHTTPProxyStatus(conn, http.StatusBadGateway, "")
		return
	}
	resp.Close = true
	resp.Header.Set("Connection", "close")
	_ = conn.SetDeadline(time.Time{})
	if err := resp.Write(conn); err != nil {
		s.eng.logs.debugf("http", "write response to client failed: %v", err)
	}
}

func checkHTTPProxyAuth(req *http.Request, auth socksAuth) bool {
	header := strings.TrimSpace(req.Header.Get("Proxy-Authorization"))
	if header == "" {
		return false
	}
	parts := strings.Fields(header)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Basic") {
		return false
	}
	decoded, err := base64.StdEncoding.DecodeString(parts[1])
	if err != nil {
		return false
	}
	raw := string(decoded)
	idx := strings.IndexByte(raw, ':')
	if idx < 0 {
		return false
	}
	user := raw[:idx]
	pass := raw[idx+1:]
	userOK := subtle.ConstantTimeCompare([]byte(user), []byte(auth.username)) == 1
	passOK := subtle.ConstantTimeCompare([]byte(pass), []byte(auth.password)) == 1
	return userOK && passOK
}

func ensureHostPort(hostport, defaultPort string) string {
	hostport = strings.TrimSpace(hostport)
	if hostport == "" {
		return ""
	}
	if _, _, err := net.SplitHostPort(hostport); err == nil {
		return hostport
	}
	if strings.HasPrefix(hostport, "[") && strings.HasSuffix(hostport, "]") {
		return hostport + ":" + defaultPort
	}
	if strings.Count(hostport, ":") > 1 {
		return net.JoinHostPort(hostport, defaultPort)
	}
	return net.JoinHostPort(hostport, defaultPort)
}

func writeHTTPProxyStatus(w io.Writer, status int, extraHeaders string) error {
	text := http.StatusText(status)
	body := text + "\n"
	_, err := fmt.Fprintf(
		w,
		"HTTP/1.1 %d %s\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: %d\r\n%s\r\n%s",
		status,
		text,
		len(body),
		extraHeaders,
		body,
	)
	return err
}
