package core

import "testing"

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
