package com.emmaneyboy.multdnstt.speedtest

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.emmaneyboy.multdnstt.data.AppRepository
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.data.SpeedTestRepository
import com.emmaneyboy.multdnstt.data.model.SpeedTestHistory
import com.emmaneyboy.multdnstt.data.model.SpeedTestMode
import com.emmaneyboy.multdnstt.data.model.SpeedTestResult
import com.emmaneyboy.multdnstt.engine.EngineConfigFactory
import com.emmaneyboy.multdnstt.engine.EngineHolder
import com.emmaneyboy.multdnstt.util.formatMbps
import com.emmaneyboy.multdnstt.vpn.HevTunnel
import com.emmaneyboy.multdnstt.vpn.VpnController
import com.emmaneyboy.multdnstt.vpn.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SpeedTestUiState(
    val running: Boolean = false,
    val live: SpeedTestLive = SpeedTestLive(),
    val result: SpeedTestResult? = null,
    val error: String = "",
)

/**
 * App-scoped owner of the single running speedtest. Survives navigation away
 * from the speedtest screen, monitors tunnel health in tunnel mode, persists
 * completed runs and bridges state to the UI.
 */
class SpeedTestController(
    context: Context,
    private val scope: CoroutineScope,
    private val repository: SpeedTestRepository,
    private val appRepository: AppRepository,
    private val engine: SpeedTestEngine = SpeedTestEngine(),
) {
    private val appContext = context.applicationContext

    private val _state = MutableStateFlow(SpeedTestUiState())
    val state: StateFlow<SpeedTestUiState> = _state.asStateFlow()
    val history: StateFlow<SpeedTestHistory> = repository.state

    private var activeJob: Job? = null
    @Volatile
    private var runToken: Int = 0
    @Volatile
    private var cancelledByUser = false
    @Volatile
    private var tunnelLost = false

    init {
        scope.launch { repository.ensureLoaded() }
    }

    fun start(mode: SpeedTestMode) {
        if (activeJob?.isActive == true || _state.value.running) return
        val token = ++runToken
        cancelledByUser = false
        tunnelLost = false
        _state.value = SpeedTestUiState(
            running = true,
            live = SpeedTestLive(phase = SpeedPhase.PING, message = "Preparing"),
            result = null,
            error = "",
        )

        activeJob = scope.launch(Dispatchers.IO) {
            try {
                repository.ensureLoaded()
                val prefs = repository.state.value.preferences
                val factory = createFactory(mode)
                val launch = if (mode == SpeedTestMode.TUNNEL) VpnController.activeLaunch else null
                val linkMode = mode == SpeedTestMode.TUNNEL && launch?.remote != null
                val snapshot = EngineHolder.snapshot()
                val config = SpeedTestConfig(
                    mode = mode,
                    streams = prefs.streams,
                    durationSec = prefs.durationSec,
                    strategy = when {
                        linkMode -> "shared link"
                        else -> snapshot?.strategy.orEmpty()
                    },
                    cloneCount = if (linkMode) 0 else snapshot?.clones?.count { it.enabled } ?: 0,
                    network = networkLabel(),
                )

                var monitor: Job? = null
                if (mode == SpeedTestMode.TUNNEL) {
                    monitor = launch {
                        while (isActive) {
                            delay(700L)
                            if (!vpnRouteAlive()) {
                                if (runToken == token) {
                                    tunnelLost = true
                                    activeJob?.cancel()
                                }
                                break
                            }
                        }
                    }
                }

                val result = try {
                    engine.run(config, factory) { live ->
                        if (runToken == token) {
                            val current = _state.value
                            if (current.running) {
                                _state.value = current.copy(live = live)
                            }
                        }
                    }
                } finally {
                    monitor?.cancel()
                }

                if (result.downloadBps > 0.0 || result.uploadBps > 0.0) {
                    try {
                        repository.addResult(result)
                    } catch (e: Exception) {
                        LogRepository.local("warn", "speedtest", "could not save result: ${e.message}")
                    }
                    LogRepository.local("info", "speedtest", summary(result))
                }

                if (runToken == token) {
                    _state.value = SpeedTestUiState(
                        running = false,
                        live = SpeedTestLive(
                            phase = SpeedPhase.DONE,
                            phaseProgress = 1f,
                            pingMinMs = result.pingMinMs,
                            pingAvgMs = result.pingAvgMs,
                            jitterMs = result.jitterMs,
                            downloadBps = result.downloadBps,
                            uploadBps = result.uploadBps,
                        ),
                        result = result,
                        error = if (result.downloadBps <= 0.0) {
                            result.error.ifBlank { "Speed test failed" }
                        } else {
                            ""
                        },
                    )
                }
            } catch (ce: CancellationException) {
                if (runToken == token && !cancelledByUser) {
                    val message = if (tunnelLost) {
                        "VPN disconnected - speed test cancelled"
                    } else {
                        "Speed test cancelled"
                    }
                    _state.value = SpeedTestUiState(running = false, error = message)
                }
                throw ce
            } catch (e: Exception) {
                val message = e.message ?: "Speed test failed"
                if (runToken == token) {
                    _state.value = SpeedTestUiState(running = false, error = message)
                }
                LogRepository.local("warn", "speedtest", "failed: $message")
            }
        }
    }

    fun cancel() {
        cancelledByUser = true
        runToken++
        val job = activeJob
        activeJob = null
        job?.cancel()
        val current = _state.value
        if (current.running) {
            _state.value = current.copy(running = false, live = SpeedTestLive(), error = "")
        }
    }

    fun setMode(mode: SpeedTestMode) {
        scope.launch { repository.updatePreferences { it.copy(mode = mode.wire) } }
    }

    fun setStreams(streams: Int) {
        scope.launch { repository.updatePreferences { it.copy(streams = streams) } }
    }

    fun setDuration(seconds: Int) {
        scope.launch { repository.updatePreferences { it.copy(durationSec = seconds) } }
    }

    fun clearHistory() {
        scope.launch { repository.clearResults() }
    }

    private fun createFactory(mode: SpeedTestMode): ConnectionFactory {
        if (mode == SpeedTestMode.DIRECT) return DirectConnectionFactory()
        if (VpnController.state.value !is VpnState.Connected) {
            throw IllegalStateException("Connect the VPN first, or switch to Direct")
        }
        val launch = VpnController.activeLaunch
            ?: throw IllegalStateException("VPN route is unavailable; reconnect the VPN")

        // Link mode tunnels this device into another device's Hotshare SOCKS5
        // endpoint. Dialing it with the same credentials exercises that active
        // VPN connection from the device, without requiring a local engine.
        launch.remote?.let { remote ->
            return Socks5ConnectionFactory(
                proxyHost = remote.host,
                proxyPort = remote.port,
                username = remote.username,
                password = remote.password,
            )
        }

        if (EngineHolder.current() == null || !EngineHolder.isRunning()) {
            throw IllegalStateException("VPN engine is not running; reconnect the VPN")
        }
        // Use the internal hev loopback listener rather than the public/share
        // address so Hotshare bind/auth settings never affect the test path.
        val port = launch.hevSocksPort.takeIf { it in 1..65535 }
            ?: EngineConfigFactory.hevSocksPort(appRepository.state.value.settings.socksPort)
        return Socks5ConnectionFactory("127.0.0.1", port)
    }

    private fun vpnRouteAlive(): Boolean {
        if (VpnController.state.value !is VpnState.Connected) return false
        if (!HevTunnel.isRunning()) return false
        val launch = VpnController.activeLaunch ?: return false
        if (launch.remote != null) return true
        return EngineHolder.current() != null && EngineHolder.isRunning()
    }

    private fun networkLabel(): String = runCatching {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return@runCatching ""
        val network = cm.activeNetwork ?: return@runCatching "Offline"
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching ""
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Other"
        }
    }.getOrDefault("")

    private fun summary(r: SpeedTestResult): String =
        "${SpeedTestMode.fromWire(r.mode).label}: " +
            "${formatMbps(r.downloadBps)} down, ${formatMbps(r.uploadBps)} up, " +
            "ping ${String.format(java.util.Locale.US, "%.0f", r.pingAvgMs)} ms" +
            if (r.partial) " (partial: ${r.error})" else ""
}
