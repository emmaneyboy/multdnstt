package core

import (
	"errors"
	"fmt"
	"net"
	"strings"
	"time"
)

// Defaults must match the hev mapped-DNS settings written by the Android VPN
// service (MultDnsttVpnService.MAPDNS_ADDRESS / MAPDNS_CIDR). The app also sends
// them in the engine config, so these are only fallbacks.
const (
	defaultMappedDNSNetwork = "100.64.0.0/10"
	defaultMappedDNSAddress = "198.18.0.2"
	maxMappedDNSRecords     = 4096
)

var errMappedDNSMetadataUnavailable = errors.New("mapped-DNS hostname metadata unavailable")

type mappedDNSRecord struct {
	host    string
	expires time.Time
	created time.Time
}

// RegisterMappedDNSMapping records an explicit synthetic IPv4-to-hostname
// mapping supplied by a compatible TUN implementation. TTL is bounded to one
// hour and the cache is bounded to maxMappedDNSRecords. The bundled hev bridge
// uses MappedDNSResolver to read its own live table instead.
func (e *Engine) RegisterMappedDNSMapping(ipText, host string, ttlSeconds int) bool {
	if e == nil {
		return false
	}
	cfg := e.config()
	ip := net.ParseIP(strings.TrimSpace(ipText)).To4()
	host = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	if !cfg.MappedDns || ip == nil || !mappedDNSPoolContains(cfg, ip) ||
		host == "" || len(host) > 253 || net.ParseIP(host) != nil ||
		strings.ContainsAny(host, " \t\r\n/\\:") || ttlSeconds <= 0 {
		return false
	}
	if ttlSeconds > 3600 {
		ttlSeconds = 3600
	}
	now := time.Now()
	key := ip.String()
	e.mappedDNSMu.Lock()
	if e.mappedDNSRecords == nil {
		e.mappedDNSRecords = make(map[string]mappedDNSRecord)
	}
	for recordIP, record := range e.mappedDNSRecords {
		if !now.Before(record.expires) {
			delete(e.mappedDNSRecords, recordIP)
		}
	}
	if _, exists := e.mappedDNSRecords[key]; !exists && len(e.mappedDNSRecords) >= maxMappedDNSRecords {
		oldestIP := ""
		var oldest time.Time
		for recordIP, record := range e.mappedDNSRecords {
			if oldestIP == "" || record.created.Before(oldest) {
				oldestIP, oldest = recordIP, record.created
			}
		}
		delete(e.mappedDNSRecords, oldestIP)
	}
	e.mappedDNSRecords[key] = mappedDNSRecord{host: host, expires: now.Add(time.Duration(ttlSeconds) * time.Second), created: now}
	e.mappedDNSMu.Unlock()
	return true
}

func (e *Engine) mappedDNSHost(ip net.IP) (string, bool) {
	if e == nil || ip == nil {
		return "", false
	}
	key := ip.To4()
	if key == nil {
		return "", false
	}
	cfg := e.config()
	if !mappedDNSPoolContains(cfg, key) {
		return "", false
	}
	now := time.Now()
	e.mappedDNSMu.Lock()
	record, ok := e.mappedDNSRecords[key.String()]
	if ok && !now.Before(record.expires) {
		delete(e.mappedDNSRecords, key.String())
		ok = false
	}
	e.mappedDNSMu.Unlock()
	if !ok {
		e.mappedDNSMu.Lock()
		resolver := e.mappedDNSResolver
		e.mappedDNSMu.Unlock()
		if resolver == nil {
			return "", false
		}
		host := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(resolver.LookupMappedDNS(key.String()))), ".")
		if host == "" || len(host) > 253 || net.ParseIP(host) != nil ||
			strings.ContainsAny(host, " \t\r\n/\\:") {
			return "", false
		}
		e.mappedDNSMu.Lock()
		e.mappedDNSLastErr = ""
		e.mappedDNSMu.Unlock()
		return host, true
	}
	e.mappedDNSMu.Lock()
	e.mappedDNSLastErr = ""
	e.mappedDNSMu.Unlock()
	return record.host, true
}

func (e *Engine) resolveMappedDNSTCPHost(cfg Config, host string) (string, error) {
	ip := net.ParseIP(host)
	if !mappedDNSPoolContains(cfg, ip) {
		return host, nil
	}
	mappedHost, ok := e.mappedDNSHost(ip)
	if !ok {
		e.noteMappedDNSMiss(ip)
		return "", fmt.Errorf("%w for %s", errMappedDNSMetadataUnavailable, ip)
	}
	return mappedHost, nil
}

func (e *Engine) noteMappedDNSMiss(ip net.IP) {
	if e == nil {
		return
	}
	e.mappedDNSMisses.Add(1)
	e.mappedDNSMu.Lock()
	e.mappedDNSLastErr = "mapped-DNS destination " + ip.String() +
		" has no hostname metadata; update the hev mapping bridge or disable mapped DNS and reconnect"
	e.mappedDNSMu.Unlock()
}

func (e *Engine) mappedDNSDiagnostics() (int64, string) {
	if e == nil {
		return 0, ""
	}
	e.mappedDNSMu.Lock()
	lastErr := e.mappedDNSLastErr
	e.mappedDNSMu.Unlock()
	return e.mappedDNSMisses.Load(), lastErr
}

func (e *Engine) resetMappedDNSDiagnostics() {
	if e == nil {
		return
	}
	e.mappedDNSMisses.Store(0)
	e.mappedDNSMu.Lock()
	e.mappedDNSLastErr = ""
	e.mappedDNSMu.Unlock()
}

func (c Config) mappedDNSNetwork() string {
	if c.MappedDNSNetwork != "" {
		return c.MappedDNSNetwork
	}
	return defaultMappedDNSNetwork
}

func (c Config) mappedDNSAddress() string {
	if c.MappedDNSAddress != "" {
		return c.MappedDNSAddress
	}
	return defaultMappedDNSAddress
}

func mappedDNSPoolContains(c Config, ip net.IP) bool {
	if !c.MappedDns || ip == nil {
		return false
	}

	_, network, err := net.ParseCIDR(c.mappedDNSNetwork())
	return err == nil && network.Contains(ip)
}

// staleMappedDNSTarget reports whether a SOCKS CONNECT target is an unmapped
// address from hev's mapped-DNS pool.
//
// A valid synthetic IP is resolved through hev's live mapping table before
// this check; an unmapped address cannot be routed and should not occupy a
// tunnel channel. TCP to the mapped-DNS server address itself (for example
// Android Private DNS probing port 853) is useless for the same reason.
func (c Config) staleMappedDNSTarget(host string) (reason string, stale bool) {
	if !c.MappedDns {
		return "", false
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return "", false
	}
	if addr := net.ParseIP(c.mappedDNSAddress()); addr != nil && ip.Equal(addr) {
		return "TCP to the mapped-DNS server address", true
	}
	if _, network, err := net.ParseCIDR(c.mappedDNSNetwork()); err == nil && network.Contains(ip) {
		return "address from the mapped-DNS pool that is no longer mapped", true
	}
	return "", false
}
