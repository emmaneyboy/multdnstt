# Migration to original dnstt (bamsoftware)

Status: **implemented in the working tree, not committed.** All compilation,
testing and packaging is expected to happen in GitHub Actions. No local Gradle,
Go, `gomobile` or `ndk-build` run is required or assumed.

## 1. Goal

Replace the current `github.com/net2share/vaydns` client dependency with the
original dnstt implementation by David Fifield:

- Upstream: <https://www.bamsoftware.com/software/dnstt/>
- Git: <https://www.bamsoftware.com/git/dnstt.git>
- Pinned release: **20260501** (`dnstt-20260501.zip`)
- License: public domain / CC0

The Android architecture (multi-clone supervisor, per-clone resolver rotation,
SSH direct-tcpip, SOCKS5 balancer, UDPGW, hev-socks5-tunnel, Compose UI) stays
unchanged. Only the DNS tunnel transport changes.

## 2. Why the client is vendored

Upstream dnstt exposes three importable packages:

- `www.bamsoftware.com/git/dnstt.git/dns` — DNS wire format.
- `www.bamsoftware.com/git/dnstt.git/noise` — Noise NK handshake and stream.
- `www.bamsoftware.com/git/dnstt.git/turbotunnel` — packet queues and ClientID.

The actual client transport (`DNSPacketConn`, DoH and DoT packet connections,
KCP/Noise/smux setup, uTLS support) lives in the `dnstt-client` **main** package
and cannot be imported. Options considered:

| Option | Result |
| --- | --- |
| Import `dnstt-client` directly | Impossible: Go `main` packages are not importable |
| Run `dnstt-client` as a subprocess | Not viable in an Android app / gomobile |
| Reimplement the client glue | Risks protocol drift |
| **Vendor upstream and adapt the client package** | **Chosen** |

The importable packages are vendored byte-for-byte at
`go/upstream/dnstt/` and wired with a local module replacement. The client files
are copied to `go/core/dnsttclient/` with only package name, logging, lifecycle,
socket-protection and error-handling changes. The wire format is untouched.

## 3. Repository changes

### Go core

```
go/
  go.mod                       # original dnstt + KCP/smux/Noise/uTLS deps
  upstream/dnstt/
    UPSTREAM.md                # pin, source and local modifications
    COPYING, README, CHANGELOG # upstream attribution
    go.mod                     # module www.bamsoftware.com/git/dnstt.git
    dns/, noise/, turbotunnel/ # upstream packages
  core/
    dnsttclient/
      doc.go                   # provenance + change list
      client.go                # exported Dial/OpenStream/Close API
      dns.go                   # upstream DNSPacketConn + lifecycle
      http.go                  # upstream DoH transport + lifecycle
      tls.go                   # upstream DoT transport + lifecycle
      utls.go                  # upstream uTLS camouflage + protected dialer
      weightedlist.go          # upstream -utls distribution parser
      log.go                   # bridge into the app log ring
    clone.go                   # uses dnsttclient.Dial/OpenStream
    config.go                  # removed vaydns-only knobs, added utls
```

Key points:

- `go/go.mod` drops `github.com/net2share/vaydns` and the patched
  `net2share/kcp-go` replacement. It uses genuine `xtaci/kcp-go/v5` and
  `xtaci/smux`.
- Dependencies are pinned at versions already proven by the previous vaydns
  build (uTLS `v1.8.2`, KCP `v5.6.61`, smux `v1.5.50`, noise `v1.1.0`,
  `x/crypto v0.47.0`, `x/net v0.49.0`). They remain API-compatible with the
  upstream client code.
- `dnsttclient.Dial` builds one KCP/Noise/smux session per clone reconnect and
  accepts a protected `net.Dialer`/`net.ListenConfig` control hook so
  DoH/DoT/UDP sockets never loop into the TUN. The Android caller leaves the
  optional custom resolver nil because the app package is excluded from the
  VPN; host-name lookups therefore use Android's system resolver.
- `Tunnel.Close` closes smux, KCP and the resolver transport; HTTP/DoT sender
  loops exit on close instead of leaking goroutines across reconnects.
- The DNS wrapper and DoT/DoH transports now return errors instead of panicking
  on impossible frame sizes.
- Transport logs are forwarded to the in-app log ring with the clone scope.

### Kotlin

- `AppSettings` drops `dnsCompat`, `recordType`, `maxQnameLen` and
  `maxNumLabels` (vaydns-only). Old persisted JSON is still accepted because
  `Json { ignoreUnknownKeys = true }`.
- New `utls` setting: `default` (upstream uTLS fingerprint distribution) or
  `none` (standard Go TLS).
- Settings → Tunnel now shows a **TLS fingerprint (DoH/DoT)** choice instead of
  the removed dnstt wire/record/QNAME controls.
- The keep-alive interval is relabelled **Health probe interval** and drives the
  clone's direct-tcpip probe ticker (minimum 10 s). It no longer controls a
  vaydns tunnel keep-alive, because original dnstt polls automatically.

### Docs

- `README.md` updated for the original client, vendored layout and setting.
- `docs/ARCHITECTURE.md` updated for the new control hook and queue size.
- This file records the plan, decisions and verification steps.

### CI

Both workflows already run:

1. `go mod tidy`
2. `go test ./...` (compiles `core` and `core/dnsttclient` on Linux)
3. `gomobile bind -target=android/arm64`
4. Gradle assemble/sign/upload

A small **Verify vendored original dnstt** step was added before `gomobile bind`
to fail fast if the vendored files or the `go.mod` replacement go missing.

The local `replace` means `go mod tidy` does not fetch dnstt from the network;
the vendored source is used. All other modules come from the Go proxy as usual.

## 4. Feature mapping

| Previous (vaydns) | Now (original dnstt) |
| --- | --- |
| `dnstt.NewResolver(udp/dot/doh, addr)` | `dnsttclient.Dial` builds the upstream UDP/DoT/DoH transport directly |
| `Resolver.DialerControl` | `Options.Control` on `net.Dialer` / `net.ListenConfig` |
| `NewTunnelServer(domain, pubkey)` | `dns.ParseName` + `noise.DecodeKey` |
| `DnsttCompat` | Removed: original protocol is the only mode |
| `RecordType` | Removed: upstream always uses TXT queries/answers |
| `MaxQnameLen`, `MaxNumLabels` | Removed: upstream derives MTU from the domain/labels |
| `Tunnel.KeepAlive` | Removed: upstream poll timer handles idle queries |
| `Tunnel.OpenStream()` | `Tunnel.OpenStream()` (smux stream) |
| Multiple KCP/queue tuning knobs | Upstream fixed KCP window/MTU and `turbotunnel.QueueSize` |
| uTLS support inside vaydns | Upstream `-utls` code, default distribution |
| Per-clone resolver attempt rotation | Unchanged; each reconnect calls `Dial` with the next resolver |

The app-level behaviour that remains identical:

- One independently supervised tunnel + SSH transport per clone.
- Resolver rotation on reconnect.
- Health probes through `ssh.Dial("tcp", keepAliveTarget)`.
- SOCKS5 CONNECT and UDP ASSOCIATE, UDPGW pinning/failover.
- Reconcile by clone fingerprint; unchanged clones keep their sessions.
- Per-clone TX/RX counters and latency.

## 5. Protocol and server expectations

- The remote must run **dnstt-server** (original) and forward to an SSH server,
  or to a proxy that accepts the tunnel. The app still opens SSH over the first
  tunnel stream, then uses SSH `direct-tcpip` channels.
- The client uses TXT queries and expects one TXT answer per response, exactly
  as upstream `dnsResponsePayload`.
- The tunnel MTU is derived from the domain. If
  `dnsNameCapacity(domain) - 10` is below 80 bytes, the clone reports a clear
  configuration error. Keep the tunnel domain short.
- DoH and DoT require a resolver that speaks RFC 8484 / RFC 7858 and can reach
  the authoritative dnstt server.
- `utls = none` is intended for debugging or for resolvers that reject the uTLS
  ClientHello. It does not change the dnstt wire protocol.

## 6. Verification plan (GitHub Actions only)

1. Push the branch and let **Build debug APK** run. The first compile gate is
   `go test ./...`, which compiles the new `dnsttclient` package for
   `linux/amd64`; the second is `gomobile bind` for `android/arm64`.
2. Download `multdnstt-debug-apk` from the run page.
3. On a device, create a profile pointing at an original dnstt server (domain,
   public key, SSH credentials) and at least one enabled resolver.
4. Spawn 2–3 clones and wait for **Healthy**.
5. Connect and verify TCP browsing, per-clone TX/RX, and the Dashboard.
6. Run **Diagnostics**; per-clone and per-resolver RTT should populate.
7. Toggle UDP-heavy traffic and confirm UDPGW pin/failover still works.
8. Disable one clone; the others must keep serving.
9. Edit one clone's resolver/domain; only that clone should reconcile.
10. Switch TLS camouflage to **Standard Go TLS**, reconnect, and verify DoH/DoT
    still works (useful when isolating fingerprint issues).

## 7. Risks and rollback

- **Compile-time dependency drift.** The vendored client is upstream code, but
  dependency versions follow the previous project set. If a future Go toolchain
  breaks uTLS/KCP, the debug workflow fails at `go test`/`gomobile bind` before
  an APK is published.
- **Server mismatch.** A server running a vaydns-only mode will not answer
  original dnstt TXT queries. The migration assumes original dnstt servers.
- **Long domains.** Original dnstt has no QNAME override; a domain that leaves
  less than 80 bytes of payload is rejected.
- **uTLS failure.** Set `utls = none` in Settings to fall back to standard Go
  TLS without changing the server.
- **Rollback.** Revert `go/go.mod`, `go/core/clone.go`, `go/core/config.go`,
  the `go/core/dnsttclient` and `go/upstream/dnstt` directories, and the four
  Kotlin files. The rest of the engine, UI and CI are unchanged.

## 8. How to ship

The repository keeps its GitHub-Actions-only rule:

```text
git checkout -b migrate/original-dnstt
git add .
git commit -m "Migrate tunnel transport to original dnstt"
git push -u origin migrate/original-dnstt
```

Then download the debug artifact from the workflow run. For a signed release,
push a `v*` tag after the debug build is verified. Nothing has to be built on
the local machine.
