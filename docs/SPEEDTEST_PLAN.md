# Speedtest integration plan

Status: implemented (v1). This document describes the design and where each
piece lives.

## 1. Goal

Add a built-in speedtest to Multdnstt that measures latency, jitter, download
and upload against Cloudflare from **the user's device**, either:

- **Through VPN** — on this device through the active VPN connection, so the
  result describes the user's actual VPN path (device → tunnel → exit →
  Cloudflare), not the exit server's own internet speed. In normal mode it uses
  the engine's internal loopback SOCKS5 listener (`127.0.0.1:<hevSocksPort>`)
  that hev-socks5-tunnel already uses, so Hotshare bind/auth settings cannot
  interfere and no new dependency is required. In Hotshare **link mode** the
  device tunnels through another device's SOCKS5 endpoint, so the speedtest
  dials that same remote proxy with the link's credentials.
- **Direct** — a baseline from the device without the VPN.

The app package is excluded from the VPN (`addDisallowedApplication`), so
ordinary sockets from the app bypass the TUN. Tunnel mode therefore explicitly
dials the active VPN's SOCKS5 ingress instead of opening a plain socket: the
engine loopback listener in normal mode, or the remote SOCKS5 endpoint in link
mode. The target is sent as a SOCKS5 domain address so DNS is resolved at the
tunnel exit; TLS uses the platform `SSLSocketFactory` with HTTPS endpoint
identification. The run is cancelled if the active VPN disconnects or its
transport stops.

Why not the Ookla Speedtest SDK: it needs a commercial license/key, adds
megabytes to the APK, uses its own servers and telemetry, and cannot be routed
cleanly through the local SOCKS tunnel. A provider interface leaves room for a
LibreSpeed or self-hosted backend later.

## 2. User experience

New screen: **Tools → Network → Speed test**, also reachable from the
Dashboard top bar.

- Mode selector: `Through VPN` / `Direct`.
- Animated circular gauge with current phase (Ping → Download → Upload),
  progress and live throughput.
- Start / Cancel button; Cancel closes sockets immediately.
- Live throughput chart during transfer.
- Test settings: 1–8 streams (default 4) and 5–20 s duration (default 10 s).
- Result card: download, upload, ping (min/avg), jitter, streams, strategy,
  clone count, network type, data used.
- Persisted history (latest 100 results) with per-mode delta vs the previous
  run, share as text, and clear all.
- Tests are manual only; nothing runs in the background.

## 3. Measurement methodology

DNS tunnels are high-latency and often slow, so tests are time-bounded rather
than fixed-size:

1. **Ping/jitter** — 8 sequential `GET /__down?bytes=0` requests on a warm
   keep-alive TLS connection. Jitter is the mean absolute difference between
   consecutive RTTs. Failed probes are retried once; connection setup is not
   included in RTT. On HTTP 429 or a host failure the probe rotates through
   `speed.cloudflare.com` and `t0`–`t3.speed.cloudflare.com`.
2. **Download** — N parallel streams `GET /__down?bytes=250000000`, spread over
   the documented `t0`–`t3.speed.cloudflare.com` hosts. The first 1 s is
   warmup and excluded from the score. Reads use 64 KB buffers; only payload
   bytes count; sockets are closed at the deadline.
3. **Upload** — N parallel streams `POST /__up?bytes=50000000` sending
   incompressible 64 KB blocks. Only bytes successfully written+flushed count.
4. **Finish** — partial results are kept if one phase fails. If download
   produces no data, upload is skipped and the error is reported. Failed runs
   are not written to history unless some throughput was measured.

Provider: `https://speed.cloudflare.com` (anycast edge near the exit IP).
Requests send `Referer: https://speed.cloudflare.com/` and `Origin` on POST,
because Cloudflare returns HTTP 429 to large non-browser requests without
those headers. A single large download/upload request per worker avoids
reconnect bursts. The provider is behind an interface (`SpeedTestProvider`)
and can be swapped or extended.

## 4. Code map

| Path | Purpose |
| --- | --- |
| `data/model/SpeedTestModels.kt` | `SpeedTestMode`, preferences, result and history DTOs |
| `data/SpeedTestRepository.kt` | Separate DataStore (`speedtest_store`) for preferences and history |
| `speedtest/ConnectionFactory.kt` | Direct and SOCKS5 (optional auth) TLS dialers, `SocketTracker` for cancellation |
| `speedtest/HttpWire.kt` | Minimal HTTP/1.1 client: headers, content-length, chunked bodies |
| `speedtest/SpeedTestProvider.kt` | Provider interface, progress/result types, `pingStats` |
| `speedtest/CloudflareProvider.kt` | Ping/download/upload workers with warmup and live sampling |
| `speedtest/SpeedTestEngine.kt` | Phase orchestration, partial-result handling, result assembly |
| `speedtest/SpeedTestController.kt` | App-scoped run management, tunnel/disconnect monitoring, logging |
| `ui/components/SpeedTestGauge.kt` | Canvas gauge |
| `ui/screens/SpeedTestScreen.kt` | Screen, live chart, result/history cards, sharing |
| `app/src/test/.../SpeedTestEngineTest.kt` | JVM unit tests with a fake provider |

Wiring: `AppGraph.speedTestController`, `MainViewModel.speedTestState` /
`speedTestHistory` plus start/cancel/settings methods, `Routes.SPEEDTEST`,
`AppRoot` destination and top-bar shortcut, `MoreScreen` row,
`util/Format.kt` (`speedMbps`, `formatMbps`).

## 5. Concurrency, cancellation and failure handling

- A `SocketTracker` records every raw socket before connect and is closed on
  deadline or cancellation, unblocking blocked reads/writes.
- `tracked {}` runs a watcher coroutine whose `finally` closes the tracker, so
  coroutine cancellation promptly aborts blocking network I/O.
- A controller monitor polls the active VPN state every 700 ms in tunnel mode
  and cancels the test if the VPN disconnects, the TUN stops, or (local mode)
  the engine stops. This covers both local-engine and remote-link sessions.
- Only one test runs at a time; the controller rejects overlapping starts.
- Error messages from phases are joined into `result.error`; `partial=true`.

## 6. Persistence

`SpeedTestRepository` stores one JSON document in its own Preferences DataStore
key (`speedtest_json`) containing preferences and up to 100 results. Keeping it
out of `AppState` avoids triggering engine reconcile, bloating profiles and
churning profile backup exports. Each completed test logs a one-line summary
to `LogRepository` under the `speedtest` scope.

## 7. Testing

- JVM unit tests cover `pingStats`, full phase ordering, failed download
  skipping upload, and failed ping still measuring throughput
  (`SpeedTestEngineTest`).
- CI runs `./gradlew testDebugUnitTest` before assembling the debug APK.
- Manual device checks: tunnel vs direct, cancel mid-test, engine stop mid-test,
  unreachable provider, rotation, share, verify engine counters increase only
  in tunnel mode.

## 8. Risks and future work

- Cloudflare still rate-limits aggressive clients; the provider now uses
  parallel hosts and required headers, but a LibreSpeed/self-hosted fallback
  provider may be needed if 429 persists.
- Tunnel tests saturate the connection; they are never automatic.
- Upload byte accounting measures bytes handed to the local socket stack, which
  can slightly over-report at very low bandwidth due to send buffering.
- Not in v1: loaded latency/bufferbloat, server picker, LibreSpeed provider,
  per-clone speed tests (requires Go-core support for pinning a clone and could
  feed `capacityAwareBalancing`), image sharing.
