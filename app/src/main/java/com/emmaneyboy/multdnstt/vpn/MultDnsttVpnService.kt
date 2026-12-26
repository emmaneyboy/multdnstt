package com.emmaneyboy.multdnstt.vpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.emmaneyboy.multdnstt.MainActivity
import com.emmaneyboy.multdnstt.R
import com.emmaneyboy.multdnstt.core.SocketProtector
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.engine.EngineHolder
import com.emmaneyboy.multdnstt.util.RemoteProxy
import com.emmaneyboy.multdnstt.util.formatRate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground VpnService. It owns the TUN file descriptor, the Go engine and
 * hev-socks5-tunnel. All start/stop transitions are serialised through a
 * mutex so rapid toggles or a revocation cannot race.
 */
class MultDnsttVpnService : VpnService() {

    companion object {
        // Serialises start/stop/reconnect/teardown across service instances as
        // well as within one instance. A restarted service waits for the old
        // instance's asynchronous onDestroy cleanup to release the shared
        // engine and native tunnel before establishing a new one.
        private val serviceMutex = Mutex()

        // Tracks which service instance owns the process-wide engine and hev
        // bridge. A destroyed instance may finish its asynchronous cleanup
        // after a replacement service already connected; ownership ensures the
        // stale cleanup never stops the new instance's engine or reports its
        // VPN state as disconnected.
        @Volatile
        private var sharedOwner: MultDnsttVpnService? = null

        const val ACTION_START = "com.emmaneyboy.multdnstt.action.START"
        const val ACTION_STOP = "com.emmaneyboy.multdnstt.action.STOP"
        const val ACTION_RECONNECT = "com.emmaneyboy.multdnstt.action.RECONNECT"
        const val EXTRA_ENGINE_CONFIG = "engine_config"
        const val EXTRA_SPLIT_MODE = "split_mode"
        const val EXTRA_PACKAGES = "packages"
        const val EXTRA_MTU = "mtu"
        const val EXTRA_SOCKS_PORT = "socks_port"
        const val EXTRA_HEV_SOCKS_PORT = "hev_socks_port"
        const val EXTRA_LOG_LEVEL = "log_level"
        const val EXTRA_DNS1 = "dns1"
        const val EXTRA_DNS2 = "dns2"
        const val EXTRA_IPV6 = "ipv6"
        const val EXTRA_MAPPED_DNS = "mapped_dns"
        const val EXTRA_CONNECT_TIMEOUT_MS = "connect_timeout_ms"
        const val EXTRA_REMOTE_HOST = "remote_host"
        const val EXTRA_REMOTE_PORT = "remote_port"
        const val EXTRA_REMOTE_USER = "remote_user"
        const val EXTRA_REMOTE_PASS = "remote_pass"

        const val CHANNEL_ID = "vpn_status"
        private const val NOTIFICATION_ID = 0x4D44
        private const val NOTIFICATION_UPDATE_MS = 1500L
        private const val TUN_ADDRESS = "10.1.10.1"
        private const val TUN_ADDRESS6 = "fd00:2:fd00:1::1"
        private const val TUN_PREFIX = 30
        private const val TUN_PREFIX6 = 64

        // Mapped DNS: hev answers these queries locally with fake IPs from
        // MAPDNS_NETWORK and forwards the hostnames to the SOCKS server.
        internal const val MAPDNS_ADDRESS = "198.18.0.2"
        private const val MAPDNS_PORT = 53
        private const val MAPDNS_NETWORK = "100.64.0.0"
        private const val MAPDNS_NETMASK = "255.192.0.0"

        /** MAPDNS_NETWORK/MAPDNS_NETMASK in CIDR form; sent to the engine so it can refuse stale pool addresses. */
        internal const val MAPDNS_CIDR = "100.64.0.0/10"
        private const val MAPDNS_CACHE_SIZE = 10000
    }

    private data class LaunchParams(
        val engineConfig: String,
        val splitMode: String,
        val packages: List<String>,
        val mtu: Int,
        val socksPort: Int,
        val hevSocksPort: Int,
        val logLevel: String,
        val dns1: String,
        val dns2: String,
        val ipv6Enabled: Boolean,
        val mappedDns: Boolean,
        val connectTimeoutMs: Int,
        val remote: RemoteProxy? = null,
    )

    private enum class NotificationMode { CONNECTED, CONNECTING, DISCONNECTED }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Cleanup must survive cancellation of [scope] so a service teardown that
    // races an in-flight connect still releases the engine and TUN off the
    // main thread.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commandSeq = AtomicLong(0)
    private val notificationLock = Any()

    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var lastLaunch: LaunchParams? = null

    @Volatile
    private var notificationJob: Job? = null

    @Volatile
    private var notificationsEnabled = false

    @Volatile
    private var foreground = false

    @Volatile
    private var active = false

    @Volatile
    private var stopRequested = false

    @Volatile
    private var latestStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                // Mark the manual stop before launching so an in-flight connect
                // notices immediately and the latest stop request is final.
                stopRequested = true
                val seq = commandSeq.incrementAndGet()
                scope.launch { stopTunnel(seq, startId) }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val launch = readLaunch(intent)
                if (launch == null) {
                    LogRepository.local("error", "vpn", "start requested without engine config")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (active || foreground) {
                    // A manual disconnect awaiting teardown stays final, and a
                    // duplicate Start during connect must not overlap engines.
                    LogRepository.local(
                        "info",
                        "vpn",
                        if (active) "start ignored: tunnel already active"
                        else "start ignored: connection transition in progress",
                    )
                    if (active) updateLiveNotification()
                    return START_NOT_STICKY
                }
                lastLaunch = launch
                stopRequested = false
                val seq = commandSeq.incrementAndGet()
                startInForeground(
                    "Connecting…",
                    if (launch.remote != null) "Connecting to shared link" else "Bringing up dnstt clones",
                )
                scope.launch { connect(launch, seq, startId) }
                return START_NOT_STICKY
            }

            ACTION_RECONNECT -> {
                val launch = readLaunch(intent) ?: lastLaunch
                if (launch == null) {
                    LogRepository.local("warn", "vpn", "reconnect requested without launch data")
                    return START_NOT_STICKY
                }
                if (stopRequested) {
                    LogRepository.local("info", "vpn", "reconnect ignored: stop already requested")
                    return START_NOT_STICKY
                }
                lastLaunch = launch
                val seq = commandSeq.incrementAndGet()
                if (active) {
                    updateNotification("Reconnecting…", "Rebuilding dnstt transports", NotificationMode.CONNECTED)
                } else {
                    startInForeground("Reconnecting…", "Rebuilding dnstt transports")
                }
                scope.launch { reconnect(launch, seq, startId) }
                return START_NOT_STICKY
            }

            null -> {
                if (!active) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun readLaunch(intent: Intent?): LaunchParams? {
        val src = intent ?: return null
        val remoteHost = src.getStringExtra(EXTRA_REMOTE_HOST)?.takeIf { it.isNotBlank() }
        val remote = remoteHost?.let {
            RemoteProxy(
                host = it,
                port = src.getIntExtra(EXTRA_REMOTE_PORT, 1080),
                username = src.getStringExtra(EXTRA_REMOTE_USER) ?: "",
                password = src.getStringExtra(EXTRA_REMOTE_PASS) ?: "",
            )
        }
        // Link mode runs no local engine, so an empty engine config is fine there.
        val config = src.getStringExtra(EXTRA_ENGINE_CONFIG)?.takeIf { it.isNotBlank() }
            ?: if (remote != null) "" else return null
        return LaunchParams(
            engineConfig = config,
            splitMode = src.getStringExtra(EXTRA_SPLIT_MODE) ?: "all",
            packages = src.getStringArrayListExtra(EXTRA_PACKAGES) ?: arrayListOf(),
            mtu = src.getIntExtra(EXTRA_MTU, 1500),
            socksPort = src.getIntExtra(EXTRA_SOCKS_PORT, 10808),
            hevSocksPort = src.getIntExtra(EXTRA_HEV_SOCKS_PORT, 10809),
            logLevel = src.getStringExtra(EXTRA_LOG_LEVEL) ?: "info",
            dns1 = src.getStringExtra(EXTRA_DNS1) ?: "8.8.8.8",
            dns2 = src.getStringExtra(EXTRA_DNS2) ?: "8.8.4.4",
            ipv6Enabled = src.getBooleanExtra(EXTRA_IPV6, false),
            mappedDns = src.getBooleanExtra(EXTRA_MAPPED_DNS, true),
            connectTimeoutMs = src.getIntExtra(EXTRA_CONNECT_TIMEOUT_MS, 25000),
            remote = remote,
        )
    }

    private fun launchIntent(action: String, launch: LaunchParams): Intent =
        Intent(this, MultDnsttVpnService::class.java).apply {
            this.action = action
            putExtra(EXTRA_ENGINE_CONFIG, launch.engineConfig)
            putExtra(EXTRA_SPLIT_MODE, launch.splitMode)
            putStringArrayListExtra(EXTRA_PACKAGES, ArrayList(launch.packages))
            putExtra(EXTRA_MTU, launch.mtu)
            putExtra(EXTRA_SOCKS_PORT, launch.socksPort)
            putExtra(EXTRA_HEV_SOCKS_PORT, launch.hevSocksPort)
            putExtra(EXTRA_LOG_LEVEL, launch.logLevel)
            putExtra(EXTRA_DNS1, launch.dns1)
            putExtra(EXTRA_DNS2, launch.dns2)
            putExtra(EXTRA_IPV6, launch.ipv6Enabled)
            putExtra(EXTRA_MAPPED_DNS, launch.mappedDns)
            putExtra(EXTRA_CONNECT_TIMEOUT_MS, launch.connectTimeoutMs)
            launch.remote?.let {
                putExtra(EXTRA_REMOTE_HOST, it.host)
                putExtra(EXTRA_REMOTE_PORT, it.port)
                putExtra(EXTRA_REMOTE_USER, it.username)
                putExtra(EXTRA_REMOTE_PASS, it.password)
            }
        }

    private suspend fun reconnect(launch: LaunchParams, seq: Long, startId: Int) {
        serviceMutex.withLock {
            if (stopRequested || commandSeq.get() != seq) return@withLock
            if (active) {
                // Clone reconnect rebuilds transports inside the running engine;
                // the VPN service, TUN device and hev bridge stay untouched.
                LogRepository.local(
                    "info",
                    "vpn",
                    "reconnect requested; rebuilding clone transports without restarting TUN",
                )
                if (launch.remote == null) {
                    if (!EngineHolder.reconnectAll()) {
                        LogRepository.local("warn", "vpn", "clone reconnect skipped: engine unavailable")
                    }
                } else {
                    LogRepository.local("info", "vpn", "link mode has no local clone transports to rebuild")
                }
                updateLiveNotification()
                return@withLock
            }
            connectLocked(launch, seq, startId)
        }
    }

    private suspend fun connect(launch: LaunchParams, seq: Long, startId: Int) {
        serviceMutex.withLock {
            if (active || stopRequested || commandSeq.get() != seq) return@withLock
            connectLocked(launch, seq, startId)
        }
    }

    private suspend fun connectLocked(launch: LaunchParams, seq: Long, startId: Int) {
        if (stopRequested || commandSeq.get() != seq) return
        if (sharedOwner !== this) {
            // A replacement service can win the mutex before the old instance's
            // asynchronous teardown runs. Release any stale shared bridge or
            // engine here so the old cleanup can safely skip global teardown.
            runCatching { HevTunnel.stop() }
            EngineHolder.stop()
        }
        sharedOwner = this
        // A previous stop may have removed foreground state while this start
        // was queued behind the shared service mutex; always re-enter the
        // foreground.
        if (!foreground) {
            startInForeground(
                "Connecting…",
                if (launch.remote != null) "Connecting to shared link" else "Bringing up dnstt clones",
            )
        }
        startNotificationUpdates()
        try {
            VpnController.report(VpnState.Connecting)
            LogRepository.local(
                "info",
                "vpn",
                "preparing TUN (mtu=${launch.mtu}, split=${launch.splitMode}, " +
                    "ipv6=${launch.ipv6Enabled}, mapdns=${launch.mappedDns})",
            )

            val builder = this.Builder()
                .setSession("multdnstt")
                .setMtu(launch.mtu.coerceIn(1280, 8500))
                .addAddress(TUN_ADDRESS, TUN_PREFIX)
                .addRoute("0.0.0.0", 0)
                .setBlocking(false)

            if (launch.ipv6Enabled) {
                builder
                    .addAddress(TUN_ADDRESS6, TUN_PREFIX6)
                    .addRoute("::", 0)
            } else {
                LogRepository.local(
                    "info",
                    "vpn",
                    "IPv6 disabled: app traffic stays IPv4-only (enable only if the server has IPv6 egress)",
                )
            }

            if (launch.mappedDns) {
                // hev answers DNS locally and forwards hostnames to the
                // SOCKS balancer, so name resolution no longer depends on
                // the UDP gateway and apps never receive AAAA answers.
                builder.addDnsServer(MAPDNS_ADDRESS)
            } else {
                builder.addDnsServer(launch.dns1)
                builder.addDnsServer(launch.dns2)
            }

            applySplitTunnel(builder, launch.splitMode, launch.packages)

            val pfd = builder.establish()
                ?: error("VpnService.establish() returned null (permission revoked?)")
            tun = pfd
            LogRepository.local("info", "vpn", "TUN established (fd=${pfd.fd})")
            if (stopRequested || commandSeq.get() != seq) {
                teardown()
                return
            }

            if (launch.remote == null) {
                EngineHolder.start(launch.engineConfig, Protector())
                LogRepository.local("info", "vpn", "Go engine started")
            } else {
                LogRepository.local(
                    "info",
                    "vpn",
                    "link mode: tunnelling into ${launch.remote.host}:${launch.remote.port} (no local engine)",
                )
            }
            if (stopRequested || commandSeq.get() != seq) {
                teardown()
                return
            }

            val configFile = writeHevConfig(
                launch.hevSocksPort,
                launch.mtu,
                launch.logLevel,
                launch.ipv6Enabled,
                launch.mappedDns,
                launch.connectTimeoutMs,
                launch.remote,
            )
            if (!HevTunnel.start(configFile.absolutePath, pfd.fd)) {
                error("hev-socks5-tunnel failed to start; verify the native ABIs are packaged")
            }
            LogRepository.local("info", "hev", "tun2socks attached to fd ${pfd.fd}")
            if (stopRequested || commandSeq.get() != seq) {
                teardown()
                return
            }

            active = true
            registerNetworkCallback()

            val snapshot = EngineHolder.snapshot()
            val cloneCount = snapshot?.clones?.count { it.enabled } ?: 0
            VpnController.report(VpnState.Connected(System.currentTimeMillis(), cloneCount))
            updateLiveNotification()
        } catch (t: Throwable) {
            LogRepository.local(
                "error",
                "vpn",
                "connect failed: ${t.message ?: t.javaClass.simpleName}",
            )
            teardown()
            if (stopRequested || commandSeq.get() != seq) return
            VpnController.report(VpnState.Error(t.message ?: "Failed to start the VPN"))
            postDisconnectedNotification(seq)
            if (commandSeq.get() == seq) stopSelf(startId)
        }
    }

    private suspend fun stopTunnel(
        seq: Long,
        startId: Int,
        notifyDisconnected: Boolean = true,
    ) {
        stopRequested = true
        serviceMutex.withLock {
            if (commandSeq.get() != seq) return@withLock
            teardown()
            // A newer Start or Stop owns the final state/notification; only
            // tear down the old transport here.
            if (commandSeq.get() != seq) return@withLock
            VpnController.report(VpnState.Disconnected)
            if (notifyDisconnected) postDisconnectedNotification(seq, requireStopped = true)
            if (commandSeq.get() == seq) {
                if (startId > 0) stopSelf(startId) else stopSelf()
            }
        }
    }

    private fun teardown() {
        val ownsShared = sharedOwner === this
        synchronized(notificationLock) {
            notificationsEnabled = false
            notificationJob?.cancel()
            notificationJob = null
        }
        unregisterNetworkCallback()
        if (!active && tun == null && !foreground && !ownsShared) return
        active = false
        LogRepository.local("info", "vpn", "tearing down tunnel")
        if (ownsShared) {
            runCatching { HevTunnel.stop() }
            EngineHolder.stop()
            sharedOwner = null
        }
        runCatching { tun?.close() }
        tun = null
        try {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } catch (_: Throwable) {
        }
        foreground = false
    }

    private fun applySplitTunnel(builder: VpnService.Builder, splitMode: String, packages: List<String>) {
        val selected = packages.filter { it != packageName }.distinct()
        when (splitMode) {
            "only" -> {
                if (selected.isEmpty()) {
                    error("Only-selected split tunnelling needs at least one app")
                }
                selected.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onFailure { LogRepository.local("warn", "vpn", "allow $pkg failed: ${it.message}") }
                }
            }

            "bypass" -> {
                // Mandatory self-exclusion: our own resolver traffic must never
                // re-enter the tunnel.
                builder.addDisallowedApplication(packageName)
                selected.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure { LogRepository.local("warn", "vpn", "bypass $pkg failed: ${it.message}") }
                }
            }

            else -> builder.addDisallowedApplication(packageName)
        }
    }

    private fun writeHevConfig(
        hevSocksPort: Int,
        mtu: Int,
        logLevel: String,
        ipv6Enabled: Boolean,
        mappedDns: Boolean,
        connectTimeoutMs: Int,
        remote: RemoteProxy? = null,
    ): File {
        val hevLevel = if (logLevel in setOf("debug", "info", "warn", "error")) logLevel else "warn"
        val effectiveMtu = mtu.coerceIn(1280, 8500)
        val hevConnectTimeout = connectTimeoutMs.coerceIn(10000, 310000)
        val yaml = buildString {
            appendLine("tunnel:")
            appendLine("  name: tun0")
            appendLine("  mtu: $effectiveMtu")
            appendLine("  multi-queue: false")
            appendLine("  ipv4: $TUN_ADDRESS")
            if (ipv6Enabled) {
                appendLine("  ipv6: '$TUN_ADDRESS6'")
            }
            appendLine("socks5:")
            if (remote != null) {
                appendLine("  address: '${yamlEscape(remote.host)}'")
                appendLine("  port: ${remote.port.coerceIn(1, 65535)}")
                if (remote.hasAuth) {
                    appendLine("  username: '${yamlEscape(remote.username)}'")
                    appendLine("  password: '${yamlEscape(remote.password)}'")
                }
            } else {
                appendLine("  address: 127.0.0.1")
                appendLine("  port: ${hevSocksPort.coerceIn(1024, 65535)}")
            }
            appendLine("  udp: 'udp'")
            if (mappedDns) {
                appendLine("mapdns:")
                appendLine("  address: $MAPDNS_ADDRESS")
                appendLine("  port: $MAPDNS_PORT")
                appendLine("  network: $MAPDNS_NETWORK")
                appendLine("  netmask: $MAPDNS_NETMASK")
                appendLine("  cache-size: $MAPDNS_CACHE_SIZE")
            }
            appendLine("misc:")
            appendLine("  task-stack-size: 86016")
            // Keep hev's handshake budget above the Go DNS/SSH setup timeout so
            // it does not give up on a slow DNS tunnel first.
            appendLine("  connect-timeout: $hevConnectTimeout")
            appendLine("  tcp-read-write-timeout: 300000")
            appendLine("  udp-read-write-timeout: 60000")
            appendLine("  max-session-count: 1024")
            appendLine("  log-file: null")
            appendLine("  log-level: $hevLevel")
        }
        val file = File(filesDir, "hev-socks5-tunnel.yml")
        file.writeText(yaml)
        return file
    }

    private fun yamlEscape(value: String): String = value.replace("'", "''").replace("\n", " ")

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val currentNetwork = java.util.concurrent.atomic.AtomicReference<Network?>(null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!active || stopRequested) return
                runCatching { setUnderlyingNetworks(null) }
                val previous = currentNetwork.getAndSet(network)
                if (previous == null) {
                    LogRepository.local("info", "vpn", "initial underlying network available")
                    return
                }
                if (previous == network) {
                    return
                }
                LogRepository.local("info", "vpn", "underlying network changed")
                val healthy = EngineHolder.snapshot()?.healthy ?: 0
                if (healthy == 0) {
                    LogRepository.local("info", "vpn", "network change ignored while clones are connecting")
                    return
                }
                // The Go reconnect gate coalesces duplicate callbacks and
                // enforces cooldown. Dispatching off the callback thread keeps
                // ConnectivityManager responsive even during a reconcile.
                scope.launch {
                    if (active && !stopRequested) {
                        EngineHolder.notifyNetworkChange()
                    }
                }
            }

            override fun onLost(network: Network) {
                LogRepository.local("warn", "vpn", "underlying network lost; waiting for replacement")
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure {
            LogRepository.local("warn", "vpn", "network callback registration failed: ${it.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            (getSystemService(ConnectivityManager::class.java))?.unregisterNetworkCallback(cb)
        }
    }

    private fun startInForeground(title: String, text: String) {
        synchronized(notificationLock) {
            notificationsEnabled = true
            val mode = if (active) NotificationMode.CONNECTED else NotificationMode.CONNECTING
            val notification = buildNotification(title, text, mode, ongoing = true)
            if (!foreground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                foreground = true
            } else {
                updateNotification(title, text, mode)
            }
        }
    }

    private fun updateNotification(title: String, text: String, mode: NotificationMode) {
        synchronized(notificationLock) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            runCatching {
                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification(title, text, mode, ongoing = mode != NotificationMode.DISCONNECTED),
                )
            }
        }
    }

    private fun startNotificationUpdates() {
        synchronized(notificationLock) {
            notificationJob?.cancel()
            notificationJob = scope.launch {
                while (isActive) {
                    updateLiveNotification()
                    delay(NOTIFICATION_UPDATE_MS)
                }
            }
        }
    }

    private fun updateLiveNotification() {
        synchronized(notificationLock) {
            if (!notificationsEnabled || (!active && !foreground)) return
            val telemetry = TelemetryManager.telemetry.value
            val snapshot = EngineHolder.snapshot()
            val enabled = snapshot?.clones?.count { it.enabled }
            val cloneCount = enabled ?: 0
            val up = if (telemetry.tunRunning) telemetry.tunTxBps else telemetry.engine.txBps
            val down = if (telemetry.tunRunning) telemetry.tunRxBps else telemetry.engine.rxBps
            val current = VpnController.state.value
            if (active && enabled != null && current is VpnState.Connected && current.cloneCount != enabled) {
                // Keep the UI's connected-clone count in sync when clones are
                // added/removed after the initial connection.
                VpnController.report(VpnState.Connected(current.since, enabled))
            }
            val title = if (active) "Connected" else "Connecting…"
            val mode = if (active) NotificationMode.CONNECTED else NotificationMode.CONNECTING
            val remote = lastLaunch?.remote
            val text = if (remote != null) {
                "↑ ${formatRate(up)}   ↓ ${formatRate(down)} · via ${remote.host}:${remote.port}"
            } else {
                trafficText(up, down, cloneCount)
            }
            updateNotification(title, text, mode)
        }
    }

    private fun trafficText(upBps: Double, downBps: Double, clones: Int): String =
        "↑ ${formatRate(upBps)}   ↓ ${formatRate(downBps)} · $clones clone(s)"

    private fun postDisconnectedNotification(expectedSeq: Long? = null, requireStopped: Boolean = false) {
        synchronized(notificationLock) {
            // A newer command owns the notification state; do not let an older
            // stop overwrite a Start that already superseded it.
            if (expectedSeq != null && commandSeq.get() != expectedSeq) return
            if (requireStopped && !stopRequested) return
            val launch = lastLaunch ?: return
            val manager = getSystemService(NotificationManager::class.java) ?: return
            runCatching {
                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        "Disconnected",
                        "Tap Start to reconnect",
                        NotificationMode.DISCONNECTED,
                        ongoing = false,
                        launch = launch,
                    ),
                )
            }
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        mode: NotificationMode,
        ongoing: Boolean,
        launch: LaunchParams? = lastLaunch,
    ): android.app.Notification {
        ensureChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MultDnsttVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
        when (mode) {
            NotificationMode.CONNECTED -> {
                if (launch != null) {
                    val reconnectIntent = PendingIntent.getService(
                        this,
                        2,
                        launchIntent(ACTION_RECONNECT, launch),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    builder.addAction(0, getString(R.string.notification_reconnect), reconnectIntent)
                }
                builder.addAction(0, getString(R.string.notification_disconnect), stopIntent)
            }

            NotificationMode.CONNECTING -> {
                builder.addAction(0, getString(R.string.notification_cancel), stopIntent)
            }

            NotificationMode.DISCONNECTED -> {
                if (launch != null) {
                    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    val intent = launchIntent(ACTION_START, launch)
                    val startIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        PendingIntent.getForegroundService(this, 3, intent, flags)
                    } else {
                        PendingIntent.getService(this, 3, intent, flags)
                    }
                    builder.addAction(0, getString(R.string.notification_start), startIntent)
                }
            }
        }
        return builder.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.notification_channel_description)
                    setShowBadge(false)
                },
            )
        }
    }

    override fun onRevoke() {
        LogRepository.local("warn", "vpn", "VPN permission revoked; cleaning up")
        stopRequested = true
        val seq = commandSeq.incrementAndGet()
        scope.launch { stopTunnel(seq, latestStartId, notifyDisconnected = false) }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopRequested = true
        commandSeq.incrementAndGet()
        scope.cancel()
        // Never block the main thread behind a native engine start/stop. The
        // cleanup job waits for any in-flight transition on the shared service
        // mutex, then releases the engine and TUN off-main.
        cleanupScope.launch {
            try {
                serviceMutex.withLock {
                    val wasOwner = sharedOwner === this@MultDnsttVpnService || sharedOwner == null
                    try {
                        teardown()
                    } finally {
                        if (wasOwner) VpnController.report(VpnState.Disconnected)
                    }
                }
            } finally {
                cleanupScope.cancel()
            }
        }
        super.onDestroy()
    }

    /** Passes every Go socket through VpnService.protect(). */
    private inner class Protector : SocketProtector {
        override fun protect(fd: Int): Boolean = this@MultDnsttVpnService.protect(fd)
    }
}
