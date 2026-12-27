package core

import (
	"bytes"
	"context"
	"errors"
	"net"
	"testing"
)

type mappedDNSResolverFunc func(string) string

func (f mappedDNSResolverFunc) LookupMappedDNS(ip string) string { return f(ip) }

func TestMappedSyntheticUDPUsesNativeHostnameMapping(t *testing.T) {
	cfg := Config{MappedDns: true}
	engine := &Engine{cfg: cfg}
	engine.SetMappedDNSResolver(mappedDNSResolverFunc(func(ip string) string {
		if ip != "100.64.0.9" {
			t.Fatalf("native lookup IP = %q, want 100.64.0.9", ip)
		}
		return "video.example"
	}))

	datagram := socksUDPDatagram{
		ip:      net.ParseIP("100.64.0.9"),
		port:    443,
		payload: []byte{0xc0, 0x01},
	}
	parsed, alias, err := engine.resolveMappedUDPDestination(cfg, datagram)
	if err != nil {
		t.Fatalf("resolveMappedUDPDestination: %v", err)
	}
	if parsed.host != "video.example" || parsed.ip != nil || parsed.port != 443 {
		t.Fatalf("mapped datagram destination = %q, %v:%d", parsed.host, parsed.ip, parsed.port)
	}
	if !alias.Equal(net.ParseIP("100.64.0.9")) {
		t.Fatalf("reply alias = %v, want synthetic address 100.64.0.9", alias)
	}
	if !bytes.Equal(parsed.payload, datagram.payload) {
		t.Fatalf("payload = %x, want %x", parsed.payload, datagram.payload)
	}

	dst, err := resolveUDPDestination(context.Background(), parsed, func(_ context.Context, host string) ([]net.IP, error) {
		if host != "video.example" {
			t.Fatalf("lookup hostname = %q, want video.example", host)
		}
		return []net.IP{net.ParseIP("203.0.113.8")}, nil
	})
	if err != nil {
		t.Fatalf("resolveUDPDestination: %v", err)
	}
	if dst.String() != "203.0.113.8:443" {
		t.Fatalf("resolved target = %s, want 203.0.113.8:443", dst)
	}
}

func TestMappedSyntheticUDPDropsWhenNativeHostnameIsMissing(t *testing.T) {
	cfg := Config{MappedDns: true}
	engine := &Engine{cfg: cfg}
	_, _, err := engine.resolveMappedUDPDestination(cfg, socksUDPDatagram{ip: net.ParseIP("100.64.0.9")})
	if !errors.Is(err, errMappedDNSMetadataUnavailable) {
		t.Fatalf("error = %v, want missing mapped-DNS metadata", err)
	}
	if got := engine.mappedDNSMisses.Load(); got != 1 {
		t.Fatalf("mapped-DNS UDP misses = %d, want 1", got)
	}
}

func TestMappedSyntheticTCPUsesNativeHostnameMapping(t *testing.T) {
	cfg := Config{MappedDns: true}
	engine := &Engine{cfg: cfg}
	engine.SetMappedDNSResolver(mappedDNSResolverFunc(func(ip string) string {
		if ip != "100.64.0.9" {
			t.Fatalf("native lookup IP = %q, want 100.64.0.9", ip)
		}
		return "video.example"
	}))

	host, err := engine.resolveMappedDNSTCPHost(cfg, "100.64.0.9")
	if err != nil {
		t.Fatalf("resolveMappedDNSTCPHost: %v", err)
	}
	if host != "video.example" {
		t.Fatalf("mapped TCP hostname = %q, want video.example", host)
	}
}

func TestMappedSyntheticTCPRejectsMissingNativeHostname(t *testing.T) {
	cfg := Config{MappedDns: true}
	engine := &Engine{cfg: cfg}
	_, err := engine.resolveMappedDNSTCPHost(cfg, "100.64.0.9")
	if !errors.Is(err, errMappedDNSMetadataUnavailable) {
		t.Fatalf("error = %v, want missing mapped-DNS metadata", err)
	}
	if got := engine.mappedDNSMisses.Load(); got != 1 {
		t.Fatalf("mapped-DNS misses = %d, want 1", got)
	}
}

func TestStaleMappedDNSTarget(t *testing.T) {
	on := Config{MappedDns: true}
	cases := []struct {
		name string
		cfg  Config
		host string
		want bool
	}{
		{"pool start", on, "100.64.0.9", true},
		{"pool end", on, "100.127.255.254", true},
		{"just above pool", on, "100.128.0.1", false},
		{"just below pool", on, "100.63.255.255", false},
		{"dns server address", on, "198.18.0.2", true},
		{"hostname", on, "example.com", false},
		{"public ip", on, "8.8.8.8", false},
		{"ipv6", on, "2001:db8::1", false},
		{"mapped dns off", Config{MappedDns: false}, "100.64.0.9", false},
		{"custom pool", Config{MappedDns: true, MappedDNSNetwork: "10.0.0.0/8"}, "10.1.2.3", true},
		{"bad pool fails open", Config{MappedDns: true, MappedDNSNetwork: "bogus"}, "100.64.0.9", false},
	}
	for _, tc := range cases {
		if _, got := tc.cfg.staleMappedDNSTarget(tc.host); got != tc.want {
			t.Errorf("%s: staleMappedDNSTarget(%q) = %v, want %v", tc.name, tc.host, got, tc.want)
		}
	}
}
