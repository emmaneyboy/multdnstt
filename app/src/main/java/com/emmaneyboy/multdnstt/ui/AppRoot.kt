package com.emmaneyboy.multdnstt.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.ui.screens.ClonesScreen
import com.emmaneyboy.multdnstt.ui.screens.DashboardScreen
import com.emmaneyboy.multdnstt.ui.screens.DiagnosticsScreen
import com.emmaneyboy.multdnstt.ui.screens.HotshareScreen
import com.emmaneyboy.multdnstt.ui.screens.LogsScreen
import com.emmaneyboy.multdnstt.ui.screens.MoreScreen
import com.emmaneyboy.multdnstt.ui.screens.ProfilesScreen
import com.emmaneyboy.multdnstt.ui.screens.ResolversScreen
import com.emmaneyboy.multdnstt.ui.screens.SettingsScreen
import com.emmaneyboy.multdnstt.ui.screens.SpeedTestScreen
import com.emmaneyboy.multdnstt.ui.screens.SplitTunnelScreen
import com.emmaneyboy.multdnstt.vpn.VpnState

private data class BottomItem(val route: String, val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(
    vm: MainViewModel,
    onToggleVpn: () -> Unit,
    onConnectLink: (String) -> Unit,
    onMinimize: () -> Unit,
    onQuit: () -> Unit,
) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val topLevel = route == null || route in Routes.topLevel
    var showExitPrompt by remember { mutableStateOf(false) }

    // Hardware/system back on a top-level tab asks before leaving. Sub-screens
    // keep the normal back-to-previous navigation.
    BackHandler(enabled = topLevel && !showExitPrompt) { showExitPrompt = true }

    if (showExitPrompt) {
        AlertDialog(
            onDismissRequest = { showExitPrompt = false },
            title = { Text("Leave multdnstt?") },
            text = {
                Text(
                    "Minimize keeps the app and tunnel ready in the background. " +
                        "Quit closes the app; the VPN keeps running while connected.",
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { showExitPrompt = false }) { Text("Stay") }
                    TextButton(onClick = {
                        showExitPrompt = false
                        onMinimize()
                    }) { Text("Minimize") }
                    TextButton(onClick = {
                        showExitPrompt = false
                        onQuit()
                    }) { Text("Quit") }
                }
            },
        )
    }

    LaunchedEffect(Unit) {
        vm.messages.collect { message -> snackbarHostState.showSnackbar(message) }
    }
    LaunchedEffect(vpnState) {
        val error = vpnState as? VpnState.Error
        if (error != null) snackbarHostState.showSnackbar(error.message)
    }

    val items = listOf(
        BottomItem(Routes.DASHBOARD, "Home", Icons.Filled.Dashboard),
        BottomItem(Routes.CLONES, "Clones", Icons.Filled.Layers),
        BottomItem(Routes.PROFILES, "Profiles", Icons.Filled.Person),
        BottomItem(Routes.HOTSHARE, "Hotshare", Icons.Filled.Share),
        BottomItem(Routes.MORE, "Tools", Icons.Filled.MoreHoriz),
    )

    val navigate: (String) -> Unit = { destination -> navController.navigate(destination) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(Routes.title(route)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                navigationIcon = {
                    if (!topLevel) {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (route == Routes.DASHBOARD) {
                        IconButton(onClick = { navigate(Routes.DIAGNOSTICS) }) {
                            Icon(Icons.Filled.NetworkCheck, contentDescription = "Ping test")
                        }
                        IconButton(onClick = { navigate(Routes.SPEEDTEST) }) {
                            Icon(Icons.Filled.Speed, contentDescription = "Speed test")
                        }
                    }
                    if (route == Routes.DASHBOARD || route == Routes.MORE) {
                        IconButton(onClick = { navigate(Routes.LOGS) }) {
                            Icon(Icons.Filled.List, contentDescription = "Live logs")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (topLevel) {
                NavigationBar {
                    items.forEach { item ->
                        NavigationBarItem(
                            selected = route == item.route,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(item.icon, contentDescription = item.label) },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Routes.DASHBOARD,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            composable(Routes.DASHBOARD) {
                DashboardScreen(
                    vm = vm,
                    onNavigate = navigate,
                    onToggleVpn = onToggleVpn,
                    onConnectLink = onConnectLink,
                )
            }
            composable(Routes.HOTSHARE) { HotshareScreen(vm) }
            composable(Routes.CLONES) { ClonesScreen(vm) }
            composable(Routes.PROFILES) { ProfilesScreen(vm) }
            composable(Routes.RESOLVERS) { ResolversScreen(vm) }
            composable(Routes.MORE) { MoreScreen(onNavigate = navigate) }
            composable(Routes.SPLIT) { SplitTunnelScreen(vm) }
            composable(Routes.DIAGNOSTICS) { DiagnosticsScreen(vm) }
            composable(Routes.SPEEDTEST) { SpeedTestScreen(vm) }
            composable(Routes.SETTINGS) { SettingsScreen(vm) }
            composable(Routes.LOGS) { LogsScreen(vm) }
        }
    }
}
