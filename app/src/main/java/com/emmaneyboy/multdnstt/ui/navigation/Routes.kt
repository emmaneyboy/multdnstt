package com.emmaneyboy.multdnstt.ui.navigation

object Routes {
    const val DASHBOARD = "dashboard"
    const val CLONES = "clones"
    const val SHARE = "share"
    const val PROFILES = "profiles"
    const val RESOLVERS = "resolvers"
    const val MORE = "more"
    const val SPLIT = "split"
    const val DIAGNOSTICS = "diagnostics"
    const val SETTINGS = "settings"
    const val LOGS = "logs"

    val topLevel = listOf(DASHBOARD, CLONES, SHARE, MORE)

    fun title(route: String?): String = when (route) {
        DASHBOARD -> "Multdnstt"
        CLONES -> "Tunnels"
        SHARE -> "Share"
        PROFILES -> "Profiles"
        RESOLVERS -> "Resolvers"
        MORE -> "More"
        SPLIT -> "Split tunneling"
        DIAGNOSTICS -> "Diagnostics"
        SETTINGS -> "Settings"
        LOGS -> "Live logs"
        else -> "Multdnstt"
    }
}
