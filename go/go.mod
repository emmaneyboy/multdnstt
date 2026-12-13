module github.com/emmaneyboy/multdnstt

go 1.24.0

require (
	github.com/flynn/noise v1.1.0
	github.com/refraction-networking/utls v1.8.2
	github.com/xtaci/kcp-go/v5 v5.6.61
	github.com/xtaci/smux v1.5.50
	golang.org/x/crypto v0.47.0
	golang.org/x/net v0.49.0
	www.bamsoftware.com/git/dnstt.git v0.0.0-00010101000000-000000000000
)

// Original dnstt (bamsoftware) release 20260501 is vendored under
// ./upstream/dnstt. Keeping the upstream import path means the dns, noise and
// turbotunnel packages stay byte-compatible with www.bamsoftware.com/git/dnstt.git.
replace www.bamsoftware.com/git/dnstt.git => ./upstream/dnstt
