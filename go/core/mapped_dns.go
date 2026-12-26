package core

import "net"

// Defaults must match the hev mapped-DNS settings written by the Android VPN
// service (MultDnsttVpnService.MAPDNS_ADDRESS / MAPDNS_CIDR). The app also sends
// them in the engine config, so these are only fallbacks.
const (
	defaultMappedDNSNetwork = "100.64.0.0/10"
	defaultMappedDNSAddress = "198.18.0.2"
)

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

// staleMappedDNSTarget reports whether a SOCKS CONNECT target can only be a
// leftover from hev's mapped-DNS pool.
//
// With mapped DNS on, hev turns every address it handed out into a hostname
// before the request reaches SOCKS. A raw IP from that pool therefore means the
// app cached a fake address from before the mapping table was reset (VPN
// restart, recycled entry). The server cannot reach such an address, so
// dialling it only burns a tunnel channel until the connect timeout. TCP to the
// mapped-DNS server address itself (for example Android Private DNS probing
// port 853) is useless for the same reason.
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
