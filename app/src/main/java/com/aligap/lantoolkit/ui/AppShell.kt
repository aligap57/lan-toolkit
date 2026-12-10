package com.aligap.lantoolkit.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.aligap.lantoolkit.R
import com.aligap.lantoolkit.screens.DeviceDetailScreen
import com.aligap.lantoolkit.screens.DevicesScreen
import com.aligap.lantoolkit.screens.HomeScreen
import com.aligap.lantoolkit.screens.SecurityScreen
import com.aligap.lantoolkit.screens.SettingsScreen
import com.aligap.lantoolkit.screens.ToolsScreen
import kotlinx.coroutines.launch

data class ToolArgs(val host: String?, val extra: String?)

class Nav(val c: NavHostController, val openDrawer: () -> Unit) {
    fun back() { if (!c.popBackStack()) c.navigate("home") }
    fun tool(id: String, host: String? = null, extra: String? = null) =
        c.navigate("tool/$id?host=${Uri.encode(host ?: "")}&extra=${Uri.encode(extra ?: "")}")
    fun device(ip: String) = c.navigate("device/${Uri.encode(ip)}")
    fun top(route: String) = c.navigate(route) { popUpTo("home") { saveState = true }; launchSingleTop = true; restoreState = true }
}

val LocalNav = compositionLocalOf<Nav> { error("no nav") }

private data class Tab(val route: String, val label: Int, val icon: ImageVector)
private val TABS = listOf(
    Tab("home", R.string.nav_home, Icons.Filled.Home), Tab("devices", R.string.nav_devices, Icons.Filled.Devices),
    Tab("tools", R.string.nav_tools, Icons.Filled.Apps), Tab("security", R.string.nav_security, Icons.Filled.Shield),
    Tab("settings", R.string.nav_settings, Icons.Filled.Settings),
)

@Composable
fun AppShell(startRoute: String?) {
    val controller = rememberNavController()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val nav = androidx.compose.runtime.remember(controller) { Nav(controller) { scope.launch { drawer.open() } } }
    val entry by controller.currentBackStackEntryAsState()
    val route = entry?.destination?.route ?: "home"
    LaunchedEffect(startRoute) { if (startRoute != null && startRoute != "home") nav.top(startRoute) }
    val pendingRoute by com.aligap.lantoolkit.PendingRoute.route.collectAsState()
    LaunchedEffect(pendingRoute) { pendingRoute?.let { nav.tool(it.removePrefix("tool/")); com.aligap.lantoolkit.PendingRoute.route.value = null } }
    FirstLaunchNotificationPrompt()
    UpdateHost()

    Box(Modifier.fillMaxSize()) {
    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet(drawerContainerColor = Color(0xFF050506), modifier = Modifier.width(300.dp)) {
            MetalHeaderBox {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Filled.Devices, size = 46.dp); Gap(12.dp)
                    Column { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge); Text(stringResource(R.string.drawer_sub), style = MaterialTheme.typography.bodySmall, color = Mtf.Highlight) }
                }
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(TABS) { t ->
                    NavigationDrawerItem(label = { Text(stringResource(t.label)) }, icon = { Icon(t.icon, null) }, selected = route == t.route,
                        onClick = { scope.launch { drawer.close() }; nav.top(t.route) }, modifier = Modifier.padding(horizontal = 10.dp),
                        colors = NavigationDrawerItemDefaults.colors(selectedContainerColor = Mtf.ChipFill, unselectedContainerColor = Color.Transparent))
                }
                Category.entries.forEach { cat ->
                    item { SectionTitle(stringResource(cat.title), Modifier.padding(start = 18.dp)) }
                    items(TOOLS.filter { it.cat == cat && it.id != "licenses" }) { t ->
                        NavigationDrawerItem(label = { Text(stringResource(t.title)) }, icon = { Icon(t.icon, null, tint = Mtf.Accent) }, selected = false,
                            onClick = { scope.launch { drawer.close() }; nav.tool(t.id) }, modifier = Modifier.padding(horizontal = 10.dp),
                            colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = Color.Transparent))
                    }
                }
            }
        }
    }) {
        androidx.compose.runtime.CompositionLocalProvider(LocalNav provides nav) {
            Scaffold(containerColor = Color.Black, contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0), bottomBar = {
                Column {
                com.aligap.lantoolkit.screens.MiniPlayer(withNavInset = !TABS.any { it.route == route })
                if (TABS.any { it.route == route }) {
                    Box {
                        NavigationBar(containerColor = Color(0xFF070708), tonalElevation = 0.dp, modifier = Modifier.background(HeaderBrush)) {
                            TABS.forEach { t ->
                                NavigationBarItem(selected = route == t.route, onClick = { nav.top(t.route) }, icon = { Icon(t.icon, null) },
                                    label = { Text(stringResource(t.label), maxLines = 1) },
                                    colors = NavigationBarItemDefaults.colors(indicatorColor = Mtf.ChipFill, selectedIconColor = Mtf.OnChip, selectedTextColor = Mtf.Accent,
                                        unselectedIconColor = Color(0xFF9A9CA4), unselectedTextColor = Color(0xFF9A9CA4)))
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(MetallicSilverBrush))
                    }
                }
                }
            }) { pad ->
                NavHost(controller, startDestination = "home", modifier = Modifier.fillMaxSize().padding(pad)) {
                    composable("home") { HomeScreen() }
                    composable("devices") { DevicesScreen() }
                    composable("tools") { ToolsScreen() }
                    composable("security") { SecurityScreen() }
                    composable("settings") { SettingsScreen() }
                    composable("device/{ip}", listOf(navArgument("ip") { type = NavType.StringType })) { DeviceDetailScreen(it.arguments?.getString("ip") ?: "") }
                    composable("tool/{id}?host={host}&extra={extra}", listOf(
                        navArgument("id") { type = NavType.StringType },
                        navArgument("host") { type = NavType.StringType; defaultValue = "" },
                        navArgument("extra") { type = NavType.StringType; defaultValue = "" },
                    )) { be ->
                        val id = be.arguments?.getString("id") ?: ""
                        val args = ToolArgs(be.arguments?.getString("host")?.ifBlank { null }, be.arguments?.getString("extra")?.ifBlank { null })
                        val tool = TOOLS.firstOrNull { it.id == id }
                        if (tool != null) tool.screen(args) else Text("Unknown tool $id")
                    }
                }
            }
        }
    }
    // full-screen music player overlay: slides up from the mini player; Back / swipe down collapses it to the mini player
    androidx.compose.animation.AnimatedVisibility(com.aligap.lantoolkit.data.Playback.showPlayer && com.aligap.lantoolkit.data.Playback.controller != null,
        enter = androidx.compose.animation.slideInVertically(initialOffsetY = { it }), exit = androidx.compose.animation.slideOutVertically(targetOffsetY = { it })) {
        androidx.activity.compose.BackHandler { com.aligap.lantoolkit.data.Playback.showPlayer = false }
        com.aligap.lantoolkit.screens.MusicPlayer { com.aligap.lantoolkit.data.Playback.showPlayer = false }
    }
    // full-screen file viewers (image / video / text) overlay, in the activity window so they cover the whole display including the system-bar areas
    val ov = com.aligap.lantoolkit.screens.ViewerOverlay.current
    if (ov != null) {
        val close = { com.aligap.lantoolkit.screens.ViewerOverlay.current = null; ov.second() }
        if (ov.first is com.aligap.lantoolkit.screens.Viewer.Media) com.aligap.lantoolkit.screens.VideoPlayerScreen((ov.first as com.aligap.lantoolkit.screens.Viewer.Media).url, (ov.first as com.aligap.lantoolkit.screens.Viewer.Media).title, close)
        else com.aligap.lantoolkit.screens.ViewerHost(ov.first, ov.third, close)
    }
    }
}

/** Top-level screens: menu button opens the drawer, search jumps to the tools search. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopLevelScaffold(title: String, scroll: Boolean = true, actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    val nav = LocalNav.current
    Scaffold(containerColor = Color.Black, contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0), topBar = {
        MetalHeaderBox {
            TopAppBar(title = { Text(title) }, navigationIcon = { IconButton(onClick = nav.openDrawer) { Icon(Icons.Filled.Menu, stringResource(R.string.menu)) } },
                actions = { actions(); IconButton(onClick = { nav.top("tools") }) { Icon(Icons.Filled.Search, stringResource(R.string.search_tools)) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent))
        }
    }) { pad ->
        val m = Modifier.fillMaxSize().padding(pad).padding(horizontal = 14.dp)
        Column(if (scroll) m.verticalScroll(androidx.compose.foundation.rememberScrollState()) else m) { VGap(8.dp); content(); VGap(16.dp) }
    }
}

