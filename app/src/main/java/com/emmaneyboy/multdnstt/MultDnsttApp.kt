package com.emmaneyboy.multdnstt

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.engine.AppGraph
import com.emmaneyboy.multdnstt.vpn.MultDnsttVpnService
import com.emmaneyboy.multdnstt.vpn.TelemetryManager

class MultDnsttApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        createNotificationChannel()
        LogRepository.local(
            "info",
            "app",
            "multdnstt ${BuildConfig.VERSION_NAME} (go core ${BuildConfig.GO_CORE_VERSION}) started",
        )
        TelemetryManager.start(AppGraph.appScope)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(MultDnsttVpnService.CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                MultDnsttVpnService.CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            },
        )
    }
}
