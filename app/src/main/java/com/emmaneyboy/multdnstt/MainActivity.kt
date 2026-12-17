package com.emmaneyboy.multdnstt

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.ui.AppRoot
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.theme.MultDnsttTheme
import com.emmaneyboy.multdnstt.vpn.VpnController
import com.emmaneyboy.multdnstt.vpn.VpnLaunch
import com.emmaneyboy.multdnstt.vpn.VpnState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        const val ACTION_TOGGLE_VPN = "com.emmaneyboy.multdnstt.action.TOGGLE_VPN"
    }

    private val vm: MainViewModel by viewModels()
    private var pendingLaunch: VpnLaunch? = null

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val launch = pendingLaunch
            pendingLaunch = null
            if (result.resultCode == Activity.RESULT_OK && launch != null) {
                VpnController.start(this, launch)
            } else {
                LogRepository.local("warn", "vpn", "VPN permission was not granted")
                VpnController.report(VpnState.Error("VPN permission was not granted"))
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LogRepository.local(
                if (granted) "info" else "warn",
                "app",
                if (granted) "Notification permission granted" else "Notification permission denied",
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermission()
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            MultDnsttTheme(mode = state.settings.themeMode) {
                AppRoot(
                    vm = vm,
                    onToggleVpn = { toggleVpn() },
                    onConnectLink = { link -> connectViaLink(link) },
                    onMinimize = { moveTaskToBack(true) },
                    onQuit = { finishAndRemoveTask() },
                )
            }
        }
        if (savedInstanceState == null) handleActionIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleActionIntent(intent)
    }

    /** Handles the Quick Settings tile launching the activity to connect. */
    private fun handleActionIntent(intent: Intent?) {
        if (intent?.action != ACTION_TOGGLE_VPN) return
        intent.action = null
        lifecycleScope.launch {
            vm.awaitLoaded()
            toggleVpn()
        }
    }

    private fun toggleVpn() {
        if (VpnController.state.value.isActive) {
            vm.disconnect()
            return
        }
        val launch = vm.prepareLaunch() ?: return
        startWithPermission(launch)
    }

    private fun connectViaLink(link: String) {
        if (VpnController.state.value.isActive) {
            vm.disconnect()
            return
        }
        val launch = vm.prepareLinkLaunch(link) ?: return
        vm.recordRecentLink(link)
        startWithPermission(launch)
    }

    private fun startWithPermission(launch: VpnLaunch) {
        val prepareIntent = VpnController.prepare(this)
        if (prepareIntent == null) {
            VpnController.start(this, launch)
        } else {
            pendingLaunch = launch
            runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                .onFailure {
                    pendingLaunch = null
                    VpnController.report(VpnState.Error(it.message ?: "Cannot request VPN permission"))
                }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
