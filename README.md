# multdnstt

Native Android VPN client for a **multi-clone dnstt + SSH + SOCKS5** setup, with
UDP via **udpgw**, a Go core bound through **gomobile**, and **hev-socks5-tunnel**
bridging the Android TUN device to the local balancer.

Package: `com.emmaneyboy.multdnstt` · App name: `multdnstt`

> **Build rule for this repository: GitHub Actions only.**
> Nothing in this project is meant to be compiled, signed or packaged on a local
> PC. Push a branch or a `v*` tag and the workflows build the Go `.aar`, stage
> the hev-socks5-tunnel natives, compile the APK and (for tags) sign and publish
> the release using GitHub Secrets. Do not run Gradle, `gomobile`, `ndk-build`,
> Go or `keytool` locally.
>
> The Go core now uses the **original dnstt** (bamsoftware) protocol. See
> [docs/MIGRATION_DNSTT.md](docs/MIGRATION_DNSTT.md) for the migration record
> and the vendored upstream layout.

---

## 1. What it does

* Runs **N dnstt tunnel clones** in-process, each with its own DNS resolver
  assignment, SSH transport and health supervisor. Resolvers are scored
  continuously (RTT, success rate, timeouts, soft failures), fallback
  resolvers keep being probed in the background, and clones spread across
  healthy resolvers instead of crowding one throttled resolver.
* Exposes a **local SOCKS5 balancer on `127.0.0.1:10808`** (TCP CONNECT + UDP
  ASSOCIATE) used by hev-socks5-tunnel. Optional **Hotshare** can bind the
  same balancer on `0.0.0.0` (LAN/Wi-Fi/hotspot) with optional
  username/password auth and QR codes, exposing both SOCKS5 and an HTTP proxy
  (absolute-URI `http://` + HTTPS `CONNECT`) on the shared port; udpgw stays
  loopback-only.
* Named transport presets (**Balanced**, **Low latency**, **Max throughput**)
  map onto the existing buffers/KCP/timeout/poll knobs and reconcile through
  the normal clone fingerprint path.
* Relays UDP through **SSH direct-tcpip to `127.0.0.1:7300`** using the badvpn
  **udpgw** framing, pinned to one healthy clone at a time with automatic
  failover. A local `127.0.0.1:7300` forwarder is also provided.
* Keeps the Kotlin layer thin: the Go core owns transports, balancing, health,
  telemetry and diagnostics; Compose only renders state and sends JSON config.
* **Fault isolation**: a clone that times out, loses DNS, drops SSH channels or
  is quarantined is removed from routing. Healthy clones and their active
  sessions keep running; VpnService is never torn down because of one clone.
* **Non-destructive editing**: configuration changes are diffed by clone
  fingerprint. Unchanged clones are untouched, changed clones are rebound,
  added clones start independently, deleted clones only tear down their own
  resources.
* Full clone/profile/resolver CRUD, profile-only export/import, bulk and
  per-profile clone clearing, random per-clone resolver assignment, split
  tunneling, selectable load-balancing strategies, live traffic stats with
  reset, ping diagnostics, live logs, battery helpers and Material 3
  light/dark themes.

---

## 2. Architecture

```
 ┌───────────────────────────── Android app process ─────────────────────────────┐
 │                                                                               │
 │  Compose UI (Material 3)                                                      │
 │     │ StateFlow / collectAsStateWithLifecycle                                  │
 │     ▼                                                                         │
 │  MainViewModel ── AppRepository (DataStore JSON)                              │
 │     │                         │                                               │
 │     │ VpnController           │ EngineConfigFactory → JSON                    │
 │     ▼                         ▼                                               │
 │  MultDnsttVpnService ── EngineHolder ── gomobile .aar (Go)                     │
 │     │   │                    │                                                │
 │     │   │                    ├── clone #1 ─ dnstt(KCP/smux/noise) ─ SSH ─┐    │
 │     │   │                    ├── clone #2 ─ dnstt ────────────────── SSH ─┤    │
 │     │   │                    └── clone #N ─ dnstt ────────────────── SSH ─┤    │
 │     │   │                         SOCKS5 balancer 127.0.0.1:10808 ◄───────┘    │
 │     │   │                         udpgw bridge 127.0.0.1:7300                  │
 │     │   ▼                                                                     │
 │     │  hev-socks5-tunnel (libhev-socks5-tunnel.so)                            │
 │     ▼                                                                         │
 │  TUN fd  ◄──── VpnService.Builder (routes, DNS, split tunneling)              │
 └───────────────────────────────────────────────────────────────────────────────┘
```

Traffic path for TCP: app → TUN → hev → SOCKS5 CONNECT → picked healthy clone →
SSH `direct-tcpip` channel → internet.

Traffic path for UDP: app → TUN → hev → SOCKS5 UDP ASSOCIATE → pinned clone →
udpgw frame over SSH `direct-tcpip 127.0.0.1:7300` → internet.

All Go sockets (resolver UDP sockets, DoT/DoH TLS sockets, diagnostics) are
protected through `VpnService.protect(fd)` so they never re-enter the tunnel.
The app package itself is excluded from the VPN, so resolver host-name lookups
also stay outside the TUN.

---

## 3. Repository layout

```
.github/workflows/
  build-debug.yml          # push/PR/manual → debug APK artifact
  release.yml              # v* tag → signed APK + AAB → GitHub Release
app/
  build.gradle.kts          # env-driven signing, ABI filters, R8
  proguard-rules.pro        # keeps gomobile + hev JNI + serialization
  libs/                     # gomobile output (created in CI)
  src/main/
    AndroidManifest.xml
    java/hev/htproxy/TProxyService.kt       # exact hev JNI class
    java/com/emmaneyboy/multdnstt/
      MainActivity.kt, MultDnsttApp.kt
      data/                 # models, DataStore repository, log buffer
      engine/               # JSON DTOs, config factory, gomobile holder
      vpn/                  # VpnService, controller, hev wrapper, telemetry
      ui/                   # Compose theme, navigation, components, screens
      util/                 # formatting, battery helper, app list
    res/                    # theme, notification icon, launcher icon
go/
  go.mod
  upstream/dnstt/           # vendored original dnstt 20260501 (dns/noise/turbotunnel)
  core/
    doc.go, engine.go, config.go, clone.go, socks.go, udpgw.go,
    ping.go, logs.go, stats.go
    dnsttclient/            # adapted upstream dnstt-client transport (Dial/OpenStream)
docs/
  ARCHITECTURE.md
  MIGRATION_DNSTT.md
  SIGNING.md
```

---

## 4. CI workflows (current syntax)

Both workflows are self-contained: they install JDK 17, Go, the Android SDK/NDK,
stage hev-socks5-tunnel, build the gomobile AAR, generate the Gradle wrapper in
an isolated empty project (so wrapper generation never resolves `:classpath` or
touches Maven), and then build the app.

### 4.1 `.github/workflows/build-debug.yml`

Triggers: `push` (all branches), `pull_request`, `workflow_dispatch`.

1. `actions/checkout@v7`
2. `actions/setup-java@v6` (Temurin 17)
3. `actions/setup-go@v5` (stable)
4. `android-actions/setup-android@v3`
5. `gradle/actions/setup-gradle@v4`
6. Build **hev-socks5-tunnel** `2.21.0` from the tagged source with `ndk-build`
   (`APP_PLATFORM=android-24`, `-DANDROID` so the JNI bridge is compiled) for
   `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64` and copy each resulting
   `libhev-socks5-tunnel.so` into its matching `app/src/main/jniLibs/<abi>`
   folder. If the source build fails, the official prebuilt Android natives for
   all four ABIs are downloaded as a fallback.
7. `gomobile bind -target=android/arm,android/arm64,android/386,android/amd64
   -androidapi 24 -javapkg=com.emmaneyboy.multdnstt ./core` →
   `app/libs/multdnstt-core.aar` (one AAR containing all four ABIs).
8. `./gradlew assembleDebug` — Gradle ABI splits produce one APK per ABI plus a
   universal APK containing all four.
9. `actions/upload-artifact@v7` (`if-no-files-found: error`)

The debug APKs are uploaded as artifact **multdnstt-debug-apk**.

### 4.2 `.github/workflows/release.yml`

Triggers: push of tags matching `v*`, plus `workflow_dispatch`.
Permissions: `contents: write`.

1. `actions/checkout@v7` (`fetch-depth: 0`)
2. `actions/setup-java@v6`, `actions/setup-go@v5`,
   `android-actions/setup-android@v3`, `gradle/actions/setup-gradle@v4`
3. Materializes the release keystore **inside the runner** from
   `ANDROID_KEYSTORE_BASE64` into `$RUNNER_TEMP/release.jks` and exports
   `ANDROID_KEYSTORE_FILE`, `ANDROID_STORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
   `ANDROID_KEY_PASSWORD`. It fails fast if a secret is missing.
4. Same hev staging + gomobile AAR steps.
5. Computes `VERSION_NAME` from the tag (`v1.2.3` → `1.2.3`) and
   `VERSION_CODE` from the run number.
6. `./gradlew assembleRelease bundleRelease` with the env-driven signing config.
7. Verifies every release APK with `apksigner verify --print-certs`.
8. Copies `dist/multdnstt-<version>-<abi>.apk` for each ABI,
   `dist/multdnstt-<version>-universal.apk` and
   `dist/multdnstt-<version>.aab`.
9. **Always** deletes the keystore (`if: always()`).
10. `actions/upload-artifact@v7` for APK + AAB.
11. `softprops/action-gh-release@v3` publishes the GitHub Release for the tag
    and attaches the signed APK/AAB.

---

## 5. Required GitHub Secrets for signing

Configure these under **Settings → Secrets and variables → Actions**:

| Secret | Purpose |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 encoding of your existing release keystore (`.jks` / `.keystore`) |
| `ANDROID_STORE_PASSWORD` | Keystore store password |
| `ANDROID_KEY_ALIAS` | Release key alias |
| `ANDROID_KEY_PASSWORD` | Release key password |

Notes:

* The keystore is decoded into `$RUNNER_TEMP` only, never committed, and is
  removed in a step that runs even when the build fails. The Gradle signing
  config is entirely environment driven, so nothing sensitive is written to the
  repository.
* Export/backup your keystore separately. Losing it prevents updating an
  installed release build.
* See [docs/SIGNING.md](docs/SIGNING.md) for rotation guidance and release
  checklist.

---

## 6. How to ship a build

**Debug APK** — push any branch or open a PR. When the workflow finishes,
download `multdnstt-debug-apk` from the run page.

**Signed release** — create and push a version tag:

```
git tag v1.0.0
git push origin v1.0.0
```

The release workflow signs the APK/AAB with the secrets, publishes a GitHub
Release named after the tag, and attaches
`multdnstt-1.0.0-arm64-v8a.apk`, `multdnstt-1.0.0-armeabi-v7a.apk`,
`multdnstt-1.0.0-x86.apk`, `multdnstt-1.0.0-x86_64.apk`,
`multdnstt-1.0.0-universal.apk` + `multdnstt-1.0.0.aab`. Tags containing a `-`
(e.g. `v1.1.0-beta1`) are published as pre-releases.

You can also run `release.yml` manually; artifacts are still produced, but the
GitHub Release step only runs for `v*` tags.

---

## 7. App guide

### Dashboard
Live TX/s, RX/s, total/s plus cumulative TX/RX/total. Counters come from the TUN
interface when hev is attached, otherwise from the proxy. **Reset** zeroes all
counters without dropping the VPN. Shows active/healthy clones, open
connections, UDPGW pin, per-clone preview and battery status.

### Profiles
Create/edit/duplicate/delete profiles. A profile stores the dnstt domain, the
server public key, SSH host/port/user/password or private key, optional
keep-alive target, default resolvers and notes. Secrets are masked with a
reveal toggle. Select an active profile or spawn `+1 / +3 / +5` clones. Each
profile can be exported on its own; “Export” in the header exports every profile.

**Profile export/import** — exports contain profile details only (dnstt domain,
public key and SSH credentials). Clones, resolvers and settings are never
included. A single profile can be shared from its card, and importing adds the
profiles to the existing set: no existing profile, clone or resolver is removed.
Legacy `multdnstt://config/…` bundles are still accepted, but only their
profiles are imported.

### Clones
Every clone has independent state: `Healthy`, `Degraded`, `Connecting`,
`Reconnecting`, `Quarantined`, `Disabled`, `Stopped`. Actions: enable/disable,
edit (name, parent profile, priority, weight, resolver assignment, per-clone
overrides), duplicate, delete, shuffle resolver, ping. Quick `+1/+3/+5` spawns
from the active profile. **Clear / delete clones** removes all clones at once or
only the clones from a selected profile, without touching profiles, resolvers or
settings.

When a profile has several resolvers, each newly spawned clone gets a random
preferred resolver (the pool is shuffled, so N clones prefer different ones) and
keeps the rest of the list as ordered fallbacks. The engine therefore rotates to
another resolver on reconnect instead of staying stuck on a slow or throttled
one. **Shuffle resolver** picks another preferred resolver while keeping the old
one in the fallback pool.

### Resolvers
Reusable resolver list with UDP, DoT and DoH entries. Presets (Cloudflare,
Google, Quad9, AdGuard, GLO 1-4) can be added in one tap. Enable/disable, edit or delete
entries; deletions are removed from profile/clone assignments. A clone normally
prefers one randomly assigned resolver from its profile's list and keeps the
others as fallbacks; a manual edit can reorder or extend that pool. The engine
rotates through it on reconnect and pings each entry in diagnostics.

### Split tunneling
Three modes: **All apps**, **Bypass selected apps**, **Only selected apps**.
Searchable installed-app list with select-all/clear. Self-exclusion is mandatory
in all/bypass modes (`addDisallowedApplication(packageName)`); only mode uses
`addAllowedApplication` for each selected package.

### Load balancing
* **Adaptive (recommended default)** — blends latency, active load, recent
  failures, priority and weight; the lowest score wins and the choice
  re-evaluates on every pick.
* **Round robin** — weighted by each clone's `weight`.
* **Lowest load** — fewest active connections.
* **Latency weighted** — lowest keep-alive RTT + connection bias.
* **Failover / priority** — lowest priority value first.
* Resolver scoring runs continuously; degraded or cooling-down resolvers are
  rotated away from quickly and recovered by background probes, while
  Quick resolver probe on connect finds a usable path sooner.

New connections only use healthy clones; degraded clones are used as a last
resort. TCP setup retries up to three distinct clones before reporting failure.
UDP is pinned and re-pinned independently.

### Hotshare + QR
While the VPN is connected, **Hotshare** can optionally share the existing
balancer on the local Wi-Fi or hotspot. Off keeps the balancer loopback-only.
When on, the same shared port accepts SOCKS5 and, when enabled, HTTP proxy
traffic (`http://` absolute-URI requests and HTTPS/WebSocket `CONNECT`
tunnels). The app shows the reachable LAN/hotspot IPv4, `socks5://` and
`http://` URLs (optionally with username/password auth for both SOCKS5 RFC 1929
and HTTP Basic) and high-contrast QR codes that refresh when the address,
credentials or HTTP toggle change. HTTP mode carries TCP only; use SOCKS5 for
UDP. udpgw is never exposed. Use auth on untrusted networks; all shared clients
use this phone's tunnel bandwidth.

### Diagnostics
Shows per-clone and per-resolver RTT, live resolver health/score/success rate,
failure streaks, timeouts and soft failures, plus UDP health
(healthy/degraded/unavailable). One-tap actions re-probe resolvers and
recover/re-probe individual clones without tearing down healthy clones.
Also shows UDPGW status, pinned clone, datagram/failover counters and
battery-optimization state.

### Keep-alive
Configurable health-probe interval (seconds, minimum 10) and forward target
(`host:port`). Each clone opens an SSH direct-tcpip channel to the target as its
health probe, which proves the DNS tunnel, SSH session and remote forwarding all
work. Target/channel rejection errors are treated as "transport alive", a single
timeout no longer degrades a clone, and recent successful proxied traffic
suppresses probe-timeout false positives. Two consecutive real failures mark the
clone `Degraded`; three recycle only that clone's transport.

### Diagnostics
Measures overall reachability and per-clone/per-resolver RTT without restarting
anything. Live resolver health and UDPGW status (including pinned clone health,
datagram/failover counters) and battery-optimization state are shown.

### Logs
Bounded in-memory ring (1500 lines), drained from Go every 800 ms. Filter by
level, search across message/scope/level, pause/resume, clear, copy or export via
the share sheet. Copy/export honours both the level and search filters.

### Persistent notification
The VPN notification shows live `↑ upload` / `↓ download` rates and the current
clone count, updated every 1.5 s so it tracks clones added after connecting.
Actions are context sensitive: **Reconnect** + **Disconnect** while connected,
**Cancel** while connecting, and a dismissible **Disconnected** notification
with **Start** after an explicit stop.

### Back navigation
System back on a top-level tab opens a Stay / Minimize / Quit prompt. Sub-screens
keep normal back navigation. Minimize keeps the tunnel and UI state ready; Quit
closes the task while the foreground VPN continues if connected.

### Settings
Theme (system/light/dark), strategy (adaptive recommended default), MTU, SOCKS port,
health probe interval and target, VPN DNS1/DNS2, mapped DNS (default on), IPv6
routing (default off), UDPGW toggle/port, sticky UDP, DoH/DoT TLS camouflage
(uTLS or standard Go TLS), max connections, log level, automatic reconnect,
battery helpers, profile export/import, reset traffic, live logs, **Hotshare**
(LAN SOCKS5 toggle + optional auth), quick resolver probe-on-connect, and
**Restore default settings** (confirmation dialog; profiles, resolvers and clones
are preserved).

**Transport & performance** exposes slow-DNS tuning: send/receive buffers
(smux stream window + KCP window + socket buffers), preferred SSH cipher
(auto, ChaCha20-Poly1305, AES-GCM/CTR), experimental compression, TCP_NODELAY,
KCP low-latency mode, connect timeout, max reconnect attempts before quarantine,
and the initial / maximum DNS polling intervals. Changes recycle clones on Apply
because they are applied when a new DNS/SSH session is built.

---

## 8. Go core notes

* **dnstt** is the original bamsoftware implementation, vendored from release
  `20260501` under `go/upstream/dnstt` and adapted into `go/core/dnsttclient`.
  Each clone selects one of its configured resolvers (UDP, DoT or DoH) and
  builds a fresh KCP/smux/Noise session with a new ClientID. Queries are TXT
  records, the MTU is derived from the tunnel domain, and `OpenStream()` is the
  SSH transport. DoH/DoT use the upstream uTLS fingerprint distribution by
  default; Settings can switch to standard Go TLS for debugging.
* **SSH** uses `golang.org/x/crypto/ssh` with password and/or private-key auth.
  Channels are opened per SOCKS connection; a single SSH transport is shared by
  all channels of that clone, and a dead transport is recycled without touching
  other clones.
* **SOCKS5** is implemented in-process (RFC 1928): no-auth greeting, CONNECT and
  UDP ASSOCIATE, bounded worker pool (`MaxConns`), configurable `TCP_NODELAY`,
  pipe half-close and byte accounting per clone.
* **udpgw** implements the badvpn wire format:
  `uint16 LE length | flags(1) | conid(2 LE) | addr(4+2 or 16+2) | payload`,
  with keepalive frames (`flags=1`, `conid=0`) every 8 s (badvpn drops idle
  clients after 20 s). Replies are demultiplexed by the echoed `conid` and
  returned only to the SOCKS UDP association that owns the flow, because hev
  opens one UDP association per flow. Stickiness is enforced by the manager;
  when the pinned clone becomes unhealthy the next datagram re-pins.
* **Transport tuning** is applied when a session is built: send/receive buffers
  size the smux stream window, KCP window and socket buffers; the SSH cipher is
  offered as an ordered preference (with fallbacks); `TCP_NODELAY`, the KCP
  low-latency profile, connect timeout and DNS poll start/max are configurable.
  A global transport fingerprint forces a full clone recycle when one of these
  values changes.
* **Compression** is persisted as an experimental setting. The bundled
  `golang.org/x/crypto/ssh` client only negotiates `none`, so the engine logs
  that compression was requested but continues uncompressed rather than
  breaking compatibility with standard dnstt/sshd servers.
* **Telemetry** is computed inside Go (byte counters + BPS) and polled as JSON;
  the UI is throttled to 800 ms and log buffers are capped.
* **Reconcile** hashes each fully resolved clone config. `UpdateConfig` starts,
  restarts, keeps or removes clones by diff and reports counts. Rebind of the
  SOCKS/UDPGW listeners only happens when their ports actually change.

---

## 9. Security notes

* The SOCKS5/HTTP balancer binds loopback only (`127.0.0.1:10808`) unless **Hotshare**
  is explicitly enabled, in which case it binds `0.0.0.0:10808` with optional
  username/password auth and optional HTTP proxy support; hev uses a separate
  internal loopback listener. The udpgw bridge always binds loopback only
  (`127.0.0.1:7300`). No LAN exposure happens by default.
* Secrets are persisted in app-private DataStore storage. They are masked in the
  UI, but exported profiles/share strings **include secrets** — handle them as
  sensitive.
* SSH host keys are accepted without pinning (`InsecureIgnoreHostKey`) because
  the tunnel is already authenticated by the dnstt Noise public key. If you need
  host-key pinning, add it in `go/core/clone.go`.
* The release keystore exists only for the duration of the CI job.

---

## 10. Upstream / tooling versions

| Component | Version |
| --- | --- |
| AGP / Gradle | 8.7.3 / 8.10.2 |
| Kotlin / Compose | 2.1.0 / BOM 2024.12.01 |
| compileSdk / targetSdk / minSdk | 35 / 35 / 24 |
| ABI | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` (split APKs + universal APK) |
| Go | stable at build time (module `go 1.24`) |
| gomobile | `golang.org/x/mobile` latest at build time |
| hev-socks5-tunnel | 2.21.0 |
| QR | ZXing core 3.5.3 |
| dnstt client | Original bamsoftware dnstt `20260501` (vendored, KCP/smux/Noise) |

---

## 11. Limitations and troubleshooting

* **Remote prerequisites**: the dnstt server must forward to an SSH server
  (its target address), and the SSH server must allow `direct-tcpip` forwarding.
  For UDP, a **udpgw** server must listen on `127.0.0.1:7300` on the SSH host
  (badvpn udpgw or compatible). With mapped DNS (default) the SSH host also
  resolves app hostnames, so it must have a working system resolver; run
  `udpgw` with `--max-clients` at least equal to your clone count (badvpn
  defaults to 3) if you use several clones or non-sticky UDP.
* **Adaptive balancing and resolver health** — clones are compared by
  latency/load/failures/priority/weight/throughput; resolvers have live scores
  and are probed in the background so lossy/throttled resolvers are avoided.
* **Quarantine** — after `maxReconnect` failed attempts a clone rests for 30 s;
  the Recover button wakes it immediately without touching other clones.
* **Hotshare** — enable it from Dashboard or Settings; the QR/URLs are only shown
  while the VPN is connected, share is on, and a Wi-Fi/hotspot IPv4 exists. SOCKS5
  and HTTP share the same port and auth; HTTP handles HTTP/HTTPS CONNECT TCP traffic
  only while SOCKS5 also supports UDP. Use username/password auth on shared networks.
* **Tunnel stays in Connecting / payload too small** → confirm the server runs
  the original dnstt (not a vaydns-only mode), the public key is the server's
  64-hex Noise key, and the tunnel domain is short enough to leave at least
  80 bytes of payload. The clone log reports the effective MTU. For DoH/DoT,
  try **Standard Go TLS** in Settings if a resolver rejects the uTLS
  ClientHello.
* **TCP streams that are already open** when a clone dies are closed (SSH channels
  cannot be migrated transparently); the app retries and new connections fail
  over. UDP re-pins automatically on the next datagram.
* **System DNS** is answered locally by hev's **mapped DNS** by default: queries
  are answered with fake IPv4 addresses and the hostnames are forwarded through
  SOCKS/SSH for TCP connections. The bundled JNI bridge looks up the hostname
  for the exact synthetic address in hev's live mapping table. UDP hostname
  destinations are resolved through the protected Go resolver and then sent
  through udpgw, including when SOCKS supplies only the synthetic address;
  missing mapping metadata is rejected and shown in Diagnostics. Mapped DNS
  keeps app-side A resolution independent of the UDP gateway and never returns
  AAAA records. The GitHub Actions builds patch the pinned hev source and fail
  rather than silently using an incompatible prebuilt library. Turning mapped
  DNS off restores tunnel DNS via VPN DNS1/DNS2 (defaults `8.8.8.8`/`8.8.4.4`), which
  requires a healthy UDP gateway; disabling UDPGW then keeps TCP working but
  breaks name resolution inside the VPN. The dnstt transport resolvers are
  configured separately per clone.
* **UDP and QUIC/HTTP3 health** is tracked independently from TCP clone health.
  A clone is marked UDP-capable only after an actual datagram receives a recent
  reply from its requested destination; the app does not send arbitrary Internet
  probes. UDP remains unavailable until a real reply proves the path.
* **IPv6 is not routed by default.** The TUN advertises only IPv4 unless *Route
  IPv6 in the VPN* is enabled, because the IPv6 connection is opened by the
  dnstt/SSH server: with an IPv4-only (or blackholed) server, advertising `::/0`
  makes dual-stack sites — Google Play, YouTube, GMS — fail or time out. Enable
  it only when the server has verified IPv6 egress.
* **No clones** → connect shows a validation message; create a profile and spawn
  clones first.
* **`Failed to find package 'tools'`** → some `android-actions/setup-android`
  releases still request the removed legacy SDK `tools` package by default.
  Both workflows explicitly pass `packages: 'platform-tools'` so only maintained
  packages are installed; platform/build-tools/NDK are installed by the explicit
  `sdkmanager` step.
* **Gradle wrapper generation fails resolving `:classpath`** → the wrapper is
  generated in an isolated empty project, so it no longer configures the root
  build or downloads AGP/Kotlin artifacts. Transient repository errors during
  the real build are retried with the
  `org.gradle.internal.repository.*` system properties in `gradle.properties`.
  If a run still fails on dependency resolution, re-run the job once; persistent
  failures indicate a real repository/coordinates problem, not the wrapper.
* **hev native missing** → the service reports that hev failed to start. Check
  that the matching ABI folder (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`)
  contains `libhev-socks5-tunnel.so` and that the APK was built by the workflow
  (not a partial local build).
* **Gradle AAR missing** → `app/libs/multdnstt-core.aar` is generated by CI.
  A fresh checkout intentionally has no `.aar`; only the workflows add it.
* **16 KB page devices** → hev 2.21.0 already links with
  `max-page-size=16384`. For the Go runtime, use a recent NDK (r28+) if you need
  guaranteed 16 KB alignment; the workflows prefer the runner's NDK.
* **Battery kills** → allow battery-optimization exemption and OEM autostart.
  See the tips in Settings/Diagnostics.
* **No UDP** → verify `udpgwEnabled`, that the SSH server has udpgw on 7300, and
  that the clone is healthy. TCP can work while UDP fails.

---

## 13. Size optimizations

Both build types are intentionally slim:

* **Per-ABI APK splits plus a universal APK** — Gradle `splits.abi` produces
  separate APKs for `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64`, plus one
  universal APK with all four. The gomobile AAR, hev staging step and Gradle
  splits all cover the same ABI set.
* **R8 code shrinking + resource shrinking in both `debug` and `release`**.
  Unused Compose icons, AppCompat resources, translations and code paths are
  removed from the CI debug artifact too.
* **English-only resources** via `resourceConfigurations += listOf("en")`.
* Removed `ui-tooling`, `ui-tooling-preview` and `ui-test-manifest` from the
  packaged app (no Compose previews are shipped).
* Go core is linked with `-ldflags="-s -w" -trimpath` to drop symbol tables,
  DWARF data and build paths from `libgojni.so`.
* Packaging excludes META-INF licenses/notices/version files, Kotlin module
  metadata and coroutine debug probes.
* `dependenciesInfo { includeInApk = false; includeInBundle = false }` removes
  the dependency metadata block.
* Release AAB keeps language split support and includes all four ABIs; the
  `assembleRelease` APKs are one per ABI plus a universal APK.

The debug APK is now minified, so its stack traces are obfuscated. The mapping
file (when needed for diagnostics) is produced at
`app/build/outputs/mapping/debug/mapping.txt`.

---

## 14. Manual smoke test (on a device, no local build)

1. Install the debug APK from CI artifacts.
2. Add a profile (domain, public key, SSH credentials) and a resolver.
3. Spawn 2–3 clones; wait until they show **Healthy**.
4. Connect, accept the VPN permission, confirm the persistent notification.
5. Browse, check Dashboard TX/RX and per-clone counters, press **Reset**.
6. Disable one clone and verify the others keep serving without dropping.
7. Edit the disabled clone's resolver list and confirm only that clone is
   reconciled.
8. Run **Diagnostics**; verify per-clone and per-resolver RTT.
9. Test split tunneling in both bypass and only modes.
10. Toggle UDP-heavy traffic (e.g. a game/voice app) and watch the UDPGW pin and
    failover counters.
11. Duplicate a clone and use **Shuffle resolver**; confirm only non-current
    resolvers are picked when alternatives exist.
12. Export one profile, re-import the string, and confirm the profile is added
    while the existing profiles are untouched.
13. Use **Clear / delete clones** with “All clones” and with a single profile
    filter; profiles, resolvers and settings must remain.
