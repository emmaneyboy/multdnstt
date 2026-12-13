package com.emmaneyboy.multdnstt.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

object BatteryOptimization {

    fun isIgnoring(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** One-tap request for the "ignore battery optimisations" exemption. */
    fun requestIgnoreIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /** OEM-specific autostart/battery entry points, best effort. */
    fun oemIntent(context: Context): Intent? {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                ),
            ),
        )
        return candidates.firstOrNull { intent ->
            runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        }
    }

    val tips: List<String> = listOf(
        "Allow multdnstt to ignore battery optimisation so Android never freezes clones in the background.",
        "On Xiaomi/POCO also enable \"Autostart\" and set battery saver to \"No restrictions\".",
        "On Huawei/Honor enable \"Manual launch management\" and disable the power-intensive prompt.",
        "On Samsung set the app to \"Unrestricted\" under Battery → Background usage limits.",
        "Keep the persistent VPN notification visible: swiping it away lets some OEMs kill the service.",
    )
}
