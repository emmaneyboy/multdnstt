package com.emmaneyboy.multdnstt.ui.navigation

object Routes {
    const val DASHBOARD = "dashboard"
    const val CLONES = "clones"
    const val PROFILES = "profiles"
    const val RESOLVERS = "resolvers"
    const val MORE = "more"
    const val HOTSHARE = "hotshare"
    const val SPLIT = "split"
    const val DIAGNOSTICS = "diagnostics"
    const val SPEEDTEST = "speedtest"
    const val SETTINGS = "settings"
    const val LOGS = "logs"

    val topLevel = listOf(DASHBOARD, CLONES, PROFILES, HOTSHARE, MORE)

    fun title(route: String?): String = when (route) {
        DASHBOARD -> "Multdnstt"
        CLONES -> "Clones"
        PROFILES -> "Profiles"
        RESOLVERS -> "Resolvers"
        MORE -> "Tools"
        HOTSHARE -> "Hotshare"
        SPLIT -> "Split tunneling"
        DIAGNOSTICS -> "Diagnostics"
        SPEEDTEST -> "Speed test"
        SETTINGS -> "Settings"
        LOGS -> "Live logs"
        else -> "Multdnstt"
    }
}
