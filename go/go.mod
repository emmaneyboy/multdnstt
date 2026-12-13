module github.com/emmaneyboy/multdnstt

go 1.24.0

require (
	github.com/net2share/vaydns v0.2.8
	golang.org/x/crypto v0.47.0
)

// vaydns uses a patched kcp-go. Replace directives of dependencies are not
// inherited, so the same replace has to be declared here.
replace github.com/xtaci/kcp-go/v5 => github.com/net2share/kcp-go/v5 v5.0.0-20260325165956-416ba9d3856d
