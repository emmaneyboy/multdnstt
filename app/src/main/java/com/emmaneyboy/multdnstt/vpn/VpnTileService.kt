package com.emmaneyboy.multdnstt.vpn

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.emmaneyboy.multdnstt.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Quick Settings tile: tap to connect (opens the activity only when the VPN
 * permission prompt is still needed) and tap again to disconnect.
 */
class VpnTileService : TileService() {

    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { job ->
            job.launch {
                VpnController.state.collect { updateTile(it) }
            }
        }
        updateTile(VpnController.state.value)
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val state = VpnController.state.value
        if (state.isActive) {
            VpnController.stop(this)
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_TOGGLE_VPN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pending = PendingIntent.getActivity(
                this,
                9,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile(state: VpnState) {
        val tile = qsTile ?: return
        val label = when (state) {
            is VpnState.Connected -> if (state.viaLink) "Connected via link" else "Connected"
            VpnState.Connecting -> "Connecting…"
            is VpnState.Error -> "Error"
            else -> "Disconnected"
        }
        tile.state = if (state is VpnState.Connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "multdnstt"
        tile.contentDescription = "multdnstt — $label"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = label
        }
        tile.updateTile()
    }
}
