# Architecture notes

## Layers

| Layer | Responsibility |
| --- | --- |
| Compose UI | Renders state, edits profiles/resolvers/clones, triggers actions |
| MainViewModel | Coroutine orchestration, validation, persistence, live reconcile |
| AppRepository | Single JSON document in Preferences DataStore |
| EngineConfigFactory | Resolves profiles + overrides + resolvers into engine JSON |
| EngineHolder | Owns the gomobile `Engine`; JSON in / JSON out |
| Go core | Tunnels, SSH, SOCKS5, UDPGW, health, stats, diagnostics |
| VpnService | TUN fd, split tunneling, foreground notification, network callbacks |
| hev-socks5-tunnel | Low-overhead TUN ↔ SOCKS5 bridging (native) |

## dnstt transport

The Go core speaks the original bamsoftware dnstt protocol. `go/upstream/dnstt`
is a vendored copy of release `20260501` (`dns`, `noise`, `turbotunnel`) and
`go/core/dnsttclient` adapts the upstream `dnstt-client` main package into a
library. Each clone calls `Dial` with its chosen resolver; the returned
`Tunnel.OpenStream()` becomes the SSH transport. The wire format, TXT
encoding, padding and polling are upstream behaviour; only lifecycle, logging
and socket protection are multdnstt additions.

## Go core API (gomobile)

```go
func NewEngine(configJSON string) (*Engine, error)
func Version() string

func (e *Engine) SetProtector(p SocketProtector)   // VpnService.protect(fd)
func (e *Engine) SetMappedDNSResolver(r MappedDNSResolver)
func (e *Engine) Start() error
func (e *Engine) Stop() error
func (e *Engine) Close() error
func (e *Engine) IsRunning() bool
func (e *Engine) UpdateConfig(configJSON string) (string, error) // reconcile report
func (e *Engine) Snapshot() string
func (e *Engine) ResetStats()
func (e *Engine) DrainLogs() string
func (e *Engine) Ping(requestJSON string) string
func (e *Engine) NotifyNetworkChange()
```

`socketProtector` is a Go interface implemented by a Kotlin inner class of the
VpnService:

```kotlin
private inner class Protector : SocketProtector {
    override fun protect(fd: Int): Boolean = this@MultDnsttVpnService.protect(fd)
}
```

Every outbound socket is created with a `net.Dialer.Control` hook (or the
dnstt client `Options.Control`) that invokes it, so tunneled DNS/DoT/DoH never
loop back into the TUN device. The app package is excluded from the VPN, so
resolver and DoH host-name lookups may use the Android system resolver.

## Clone lifecycle

```
Disabled ──enable──▶ Connecting ──ok──▶ Healthy
                        │                 │ probe fails once
                        │                 ▼
                        │              Degraded ──probe fails twice──▶ Reconnecting
                        │
                        └─connect error──▶ Reconnecting ──5 failures──▶ Quarantined (60 s)
```

* Each clone has its own `context.Context`, `ssh.Client`, dnstt tunnel, backoff
  timer and counters.
* Health probes open a direct-tcpip channel to the keep-alive target; this
  exercises DNS tunnel + SSH + remote forwarding. `ssh.OpenChannelError`
  responses mean sshd answered, so they prove the transport is alive and never
  count as clone failures. One probe timeout is tolerated; two consecutive real
  failures show `Degraded`, three recycle the transport. Recent successful
  channel opens suppress probe-timeout false positives, and soft failures decay
  on the next successful dial.
* The first `onAvailable` callback after registering Android's default-network
  listener is only the current-network snapshot. Repeated callbacks for the
  same `Network` must not trigger clone reconnects. A different network only
  nudges reconnects once a clone is healthy; initial connections use their own
  retry/backoff.
* Quarantine is per clone. Other clones continue routing new connections.
* Existing channels on a degraded clone are only closed when that clone's SSH
  transport is recycled.

## Reconcile algorithm

1. Resolve each `CloneSpec` with its profile, overrides and enabled resolvers.
2. Hash the resolved clone config (SHA-256 of canonical JSON).
3. Diff against the live map by clone id:
   * same fingerprint → keep the running clone untouched;
   * different fingerprint → stop only that clone, start a replacement;
   * absent from new config → stop only that clone;
   * new id → start a new clone.
4. Compare the global transport fingerprint (buffers, SSH cipher, TCP_NODELAY,
   KCP mode, connect timeout, DNS polling, uTLS). A change recycles every clone
   because these values are read when a session is built.
5. Rebind SOCKS/UDPGW listeners only when their ports/host changed.
6. Return a report (`kept`, `restarted`, `started`, `removed`, `socksRebound`).

Profile edits propagate automatically because resolved clones change
fingerprints; untouched clones stay connected.

## Balancing

| Strategy | Selection |
| --- | --- |
| round_robin | Smooth weighted round-robin (credit += weight, pick max, subtract total); no weight cap |
| least_conn | Minimum in-flight load (`activeConns` + channels still opening) |
| weighted_least_conn | Minimum `(load + 1) / weight` |
| latency | Minimum `latency + load*10`; old RTT samples drift back to the 500 ms default |
| failover | Priority tiers; best latency+load inside the lowest tier, spill to the next tier when saturated |
| adaptive | Latency, load, time-decayed failure pressure, priority, weight, throughput; tuned by the balancer profile |
| p2c | Two random candidates, lower adaptive score wins |

Candidate set: healthy clones; degraded clones join (with a reduced share) when
fewer than two healthy clones remain, and serve alone when none are healthy.
Quarantined, reconnecting, connecting and disabled clones are never candidates.
A clone that just became healthy ramps its share up over 30 s.

Balancer profiles (`balancerProfile`): `balanced` (default), `stable` (lighter,
faster-fading failure penalties) and `unstable` (heavier, longer-lasting).
The last decision (candidate counts, pick reason, skipped clones and why) is
reported in the snapshot under `balancer`.

TCP connect attempts up to three distinct clones before failing. UDP uses its
own capability-aware selection and health state, independent of TCP clone
health. A clone is verified only after a real request receives a recent reply
from its exact destination; no arbitrary Internet probe is sent. UDP uses a
dedicated sticky pin (`udpgwManager.pinned`) and re-pins when the pin is not
healthy. QUIC/HTTP3 uses this same UDP path.

## SOCKS5

* Greeting: version 5, no-auth.
* Commands: CONNECT (0x01), UDP ASSOCIATE (0x03). BIND is rejected.
* CONNECT: resolve nothing locally; pass `host:port` to SSH direct-tcpip so the
  remote server resolves names. Successful reply uses `0.0.0.0:0`.
* UDP ASSOCIATE: reply carries the loopback relay address/port. Datagrams follow
  RFC 1928 (`RSV RSV FRAG ATYP ADDR PORT DATA`); FRAG != 0 is dropped.
* One shared loopback UDP socket. hev creates one UDP association per flow, so
  replies are demultiplexed by the `conid` echoed by udpgw and returned only to
  the SOCKS client that owns that flow (never to "the last client").
* With mapped DNS enabled, hev answers A queries locally and passes hostnames to
  the SOCKS layer. The bundled JNI bridge exposes an exact-IP lookup into hev's
  live mapping table; Go uses it for TCP CONNECT targets and UDP destinations
  that arrive as synthetic pool addresses. TCP hostnames are resolved remotely
  by SSH `direct-tcpip`; UDP hostnames are resolved by Go's protected system
  resolver, then forwarded by IP through udpgw with the original UDP port and
  payload. The resolver sockets are protected by `VpnService.protect(fd)` so
  they do not re-enter the TUN. If the exact synthetic IP has no live hostname
  metadata, the request is rejected and counted rather than guessed or resolved
  as that synthetic IP. Replies to mapped UDP destinations retain the synthetic
  source IP expected by the application.
* Go adds no hostname-to-IP cache for UDP; each hostname is resolved before
  forwarding. hev remains responsible for allocating and expiring its mapping
  table. CI fetches the pinned hev source, applies
  `native/patch_hev_mapped_dns.py`, and builds the patched JNI library; the
  workflows intentionally fail rather than package an incompatible prebuilt
  library.
* Byte counters are attached to the clone carrying the stream
  (`countingConn`), so per-clone TX/RX is exact for proxied traffic.

## UDPGW wire format

badvpn `udpgw` framing:

```
packetproto: uint16 little-endian length of the following payload
payload:     flags(1) | conid(2 little-endian) | address | udp bytes
address:     IPv4(4) + port(2, big-endian)  or  IPv6(16) + port(2)
flags:       KEEPALIVE=1 REBIND=2 DNS=4 IPV6=8
```

The manager keeps one SSH channel to `udpgwRemote` (default
`127.0.0.1:7300`) per pinned clone, allocates a `conid` per SOCKS UDP
association and destination, sends keepalives every 8 s (badvpn drops idle
clients after 20 s), and recycles the channel on error. The reply `conid`
identifies the SOCKS UDP association that owns the flow, so replies are wrapped
and returned only to that client. The optional local listener on
`127.0.0.1:7300` forwards raw udpgw TCP sessions to the pinned clone. UDPGW
channel errors are tracked by the UDPGW manager and do not count as clone
transport failures; clone health is determined by its own SSH health probes.

## Telemetry

`Snapshot()` is polled every 800 ms and returns:

```
running, startedAtMs, strategy, socksAddr,
healthy, active, total,
totalTxBytes, totalRxBytes, txBps, rxBps, activeConns, totalConns,
udpgw { enabled, pinnedCloneId, pinnedCloneName, datagrams, failovers,
        activeSessions, localAddr, lastError },
clones [ id, name, profileId, domain, state, enabled, priority, weight,
         resolver, latencyMs, txBytes, rxBytes, txBps, rxBps,
         activeConns, totalConns, failures, lastError, uptimeMs ]
```

BPS is derived from counter deltas against the previous snapshot; `ResetStats`
resets counters and rate baselines without touching transports.

Kotlin merges hev TUN counters (`TXPkts, TXBytes, RXPkts, RXBytes`) so the
Dashboard can show all-app traffic while per-clone rows show proxied traffic.

## Failures and guarantees

* A failing clone never cancels the engine or the VpnService.
* `Stop` is idempotent and cancels the engine context before closing clones,
  listeners and sessions.
* VpnService start/stop is serialised with a `Mutex`; `onRevoke` performs the same
  cleanup path as a user disconnect.
* Network changes call `NotifyNetworkChange()`, which drops stale backoff timers
  and reconnects that clone promptly.
* All buffers are bounded: log ring 900 (Go) / 1500 (UI), UDPGW destinations 512,
  SOCKS connections `MaxConns`, dnstt packet queue 128.
