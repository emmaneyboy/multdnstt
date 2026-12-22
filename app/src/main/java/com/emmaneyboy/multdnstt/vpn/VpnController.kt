package com.emmaneyboy.multdnstt.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.emmaneyboy.multdnstt.util.RemoteProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VpnState {
    val isActive: Boolean

    data object Disconnected : VpnState {
        override val isActive: Boolean = false
    }

    data object Connecting : VpnState {
        override val isActive: Boolean = true
    }

    data class Connected(val since: Long, val cloneCount: Int) : VpnState {
        override val isActive: Boolean = true
    }

    data class Error(val message: String) : VpnState {
        override val isActive: Boolean = false
    }
}

data class VpnLaunch(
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
    /** When set, tunnel into this remote SOCKS5 link instead of the local dnstt engine. */
    val remote: RemoteProxy? = null,
)

/**
 * Small bridge between Compose/ViewModel and the foreground VpnService.
 */
object VpnController {

    private val _state = MutableStateFlow<VpnState>(VpnState.Disconnected)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    /**
     * Launch parameters for the currently active VPN session. Kept so
     * device-side tools such as the speed test can reuse the exact VPN route
     * (local engine loopback or a remote Hotshare SOCKS link) instead of
     * measuring a separate path.
     */
    @Volatile
    var activeLaunch: VpnLaunch? = null
        private set

    fun prepare(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context, launch: VpnLaunch) {
        activeLaunch = launch
        _state.value = VpnState.Connecting
        val intent = Intent(context, MultDnsttVpnService::class.java).apply {
            action = MultDnsttVpnService.ACTION_START
            putExtra(MultDnsttVpnService.EXTRA_ENGINE_CONFIG, launch.engineConfig)
            putExtra(MultDnsttVpnService.EXTRA_SPLIT_MODE, launch.splitMode)
            putStringArrayListExtra(MultDnsttVpnService.EXTRA_PACKAGES, ArrayList(launch.packages))
            putExtra(MultDnsttVpnService.EXTRA_MTU, launch.mtu)
            putExtra(MultDnsttVpnService.EXTRA_SOCKS_PORT, launch.socksPort)
            putExtra(MultDnsttVpnService.EXTRA_HEV_SOCKS_PORT, launch.hevSocksPort)
            putExtra(MultDnsttVpnService.EXTRA_LOG_LEVEL, launch.logLevel)
            putExtra(MultDnsttVpnService.EXTRA_DNS1, launch.dns1)
            putExtra(MultDnsttVpnService.EXTRA_DNS2, launch.dns2)
            putExtra(MultDnsttVpnService.EXTRA_IPV6, launch.ipv6Enabled)
            putExtra(MultDnsttVpnService.EXTRA_MAPPED_DNS, launch.mappedDns)
            putExtra(MultDnsttVpnService.EXTRA_CONNECT_TIMEOUT_MS, launch.connectTimeoutMs)
            launch.remote?.let {
                putExtra(MultDnsttVpnService.EXTRA_REMOTE_HOST, it.host)
                putExtra(MultDnsttVpnService.EXTRA_REMOTE_PORT, it.port)
                putExtra(MultDnsttVpnService.EXTRA_REMOTE_USER, it.username)
                putExtra(MultDnsttVpnService.EXTRA_REMOTE_PASS, it.password)
            }
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        if (_state.value is VpnState.Disconnected) return
        val intent = Intent(context, MultDnsttVpnService::class.java).apply {
            action = MultDnsttVpnService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
            .onFailure { com.emmaneyboy.multdnstt.data.LogRepository.local("warn", "vpn", "stop request failed: ${it.message}") }
    }

    fun report(state: VpnState) {
        _state.value = state
        if (state is VpnState.Disconnected || state is VpnState.Error) {
            activeLaunch = null
        }
    }
}
