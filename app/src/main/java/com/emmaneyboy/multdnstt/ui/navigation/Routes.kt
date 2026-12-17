package com.emmaneyboy.multdnstt.ui.navigation

object Routes {
    const val DASHBOARD = "dashboard"
    const val CLONES = "clones"
    const val TUNNELS_DETAIL = "tunnels_detail"
    const val PROFILES = "profiles"
    const val RESOLVERS = "resolvers"
    const val JOIN = "join"
    const val SHARE = "share"
    const val MORE = "more"
    const val SPLIT = "split"
    const val DIAGNOSTICS = "diagnostics"
    const val SETTINGS = "settings"
    const val LOGS = "logs"

    val topLevel = listOf(DASHBOARD, CLONES, JOIN, SHARE, MORE)

    fun title(route: String?): String = when (route) {
        DASHBOARD -> "Home"
        CLONES -> "Tunnels"
        TUNNELS_DETAIL -> "Tunnels"
        PROFILES -> "Profiles"
        RESOLVERS -> "Resolvers"
        JOIN -> "Join a link"
        SHARE -> "Share"
        MORE -> "More"
        SPLIT -> "Split tunneling"
        DIAGNOSTICS -> "Diagnostics"
        SETTINGS -> "Settings"
        LOGS -> "Live logs"
        else -> "multdnstt"
    }
}