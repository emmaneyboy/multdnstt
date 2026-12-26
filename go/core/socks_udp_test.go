package core

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"testing"
	"time"
)

func TestResolveUDPDestinationForMappedDNSHostname(t *testing.T) {
	parsed := socksUDPDatagram{
		host:    "video.example",
		port:    443,
		payload: []byte{0xc0, 0x01, 0x02, 0x03},
	}
	called := false
	dst, err := resolveUDPDestination(context.Background(), parsed, func(_ context.Context, host string) ([]net.IP, error) {
		called = true
		if host != "video.example" {
			t.Fatalf("lookup host = %q, want video.example", host)
		}
		return []net.IP{net.ParseIP("203.0.113.8")}, nil
	})
	if err != nil {
		t.Fatalf("resolveUDPDestination: %v", err)
	}
	if !called {
		t.Fatal("hostname lookup was not called")
	}
	if dst.String() != "203.0.113.8:443" {
		t.Fatalf("destination = %s, want 203.0.113.8:443", dst)
	}
}

func TestParseSOCKSUDPHostnameDatagram(t *testing.T) {
	host := "video.example"
	payload := []byte{0xc0, 0x01}
	packet := []byte{0, 0, 0, socksAtypDomain, byte(len(host))}
	packet = append(packet, host...)
	packet = append(packet, 0x01, 0xbb)
	packet = append(packet, payload...)
	parsed, err := parseSocksUDPDatagram(packet)
	if err != nil {
		t.Fatalf("parseSocksUDPDatagram: %v", err)
	}
	if parsed.host != host || parsed.port != 443 {
		t.Fatalf("parsed destination = %q:%d, want %s:443", parsed.host, parsed.port, host)
	}
	if !bytes.Equal(parsed.payload, payload) {
		t.Fatalf("parsed payload = %x, want %x", parsed.payload, payload)
	}
}

func TestResolveUDPDestinationPreservesIPAndPort(t *testing.T) {
	parsed := socksUDPDatagram{ip: net.ParseIP("2001:db8::8"), port: 443}
	dst, err := resolveUDPDestination(context.Background(), parsed, func(context.Context, string) ([]net.IP, error) {
		t.Fatal("IP destination must not be resolved")
		return nil, nil
	})
	if err != nil {
		t.Fatalf("resolveUDPDestination: %v", err)
	}
	if dst.String() != "[2001:db8::8]:443" {
		t.Fatalf("destination = %s, want [2001:db8::8]:443", dst)
	}
}

func TestResolveUDPDestinationReportsLookupFailure(t *testing.T) {
	wantErr := errors.New("resolver unavailable")
	_, err := resolveUDPDestination(
		context.Background(),
		socksUDPDatagram{host: "video.example", port: 443},
		func(context.Context, string) ([]net.IP, error) { return nil, wantErr },
	)
	if !errors.Is(err, wantErr) {
		t.Fatalf("error = %v, want %v", err, wantErr)
	}
}

func TestMappedDNSPoolContainsSyntheticIPv4OnlyWhenEnabled(t *testing.T) {
	cfg := Config{MappedDns: true}
	if !mappedDNSPoolContains(cfg, net.ParseIP("100.64.1.2")) {
		t.Fatal("mapped-DNS synthetic IPv4 address was not recognized")
	}
	if mappedDNSPoolContains(cfg, net.ParseIP("203.0.113.8")) {
		t.Fatal("public IPv4 address was incorrectly recognized as synthetic")
	}
	cfg.MappedDns = false
	if mappedDNSPoolContains(cfg, net.ParseIP("100.64.1.2")) {
		t.Fatal("mapped-DNS address was recognized while mapped DNS is disabled")
	}
}

func TestSOCKSUDPAssociateReturnsRelayAddress(t *testing.T) {
	relay, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen relay: %v", err)
	}
	defer relay.Close()
	controlClient, controlServer := net.Pipe()
	defer controlClient.Close()
	server := &socksServer{udpConn: relay}
	done := make(chan error, 1)
	go func() {
		defer controlServer.Close()
		done <- server.handleUDPAssociate(controlServer)
	}()

	reply := make([]byte, 10)
	if _, err := io.ReadFull(controlClient, reply); err != nil {
		t.Fatalf("read UDP ASSOCIATE reply: %v", err)
	}
	if reply[0] != socks5Version || reply[1] != socksRepSuccess || reply[3] != socksAtypIPv4 {
		t.Fatalf("unexpected UDP ASSOCIATE reply: %x", reply)
	}
	if got, want := binary.BigEndian.Uint16(reply[8:10]), uint16(relay.LocalAddr().(*net.UDPAddr).Port); got != want {
		t.Fatalf("relay port = %d, want %d", got, want)
	}
	_ = controlClient.Close()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("handleUDPAssociate: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("UDP ASSOCIATE did not terminate after control connection closed")
	}
}
