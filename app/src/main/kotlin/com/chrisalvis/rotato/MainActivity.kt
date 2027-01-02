package com.chrisalvis.rotato

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.core.content.IntentCompat
import androidx.core.os.BundleCompat
import com.chrisalvis.rotato.data.LegacyStoragePermission
import com.chrisalvis.rotato.data.RotatoPreferences
import com.chrisalvis.rotato.data.plugins.PluginRepository
import com.chrisalvis.rotato.ui.BrainrotScreen
import com.chrisalvis.rotato.ui.BrainrotViewModel
import com.chrisalvis.rotato.ui.AboutDataSettingsScreen
import com.chrisalvis.rotato.ui.BrowseScreen
import com.chrisalvis.rotato.ui.ToolsScreen
import com.chrisalvis.rotato.ui.FirstRunTourOverlay
import com.chrisalvis.rotato.ui.DiscoverSourcesSettingsScreen
import com.chrisalvis.rotato.ui.IntegrationsSettingsScreen
import com.chrisalvis.rotato.ui.LocalSourcesScreen
import com.chrisalvis.rotato.ui.NsfwPrivacySettingsScreen
import com.chrisalvis.rotato.ui.PluginStoreScreen
import com.chrisalvis.rotato.ui.RotationWallpaperSettingsScreen
import com.chrisalvis.rotato.ui.HomeScreen
import com.chrisalvis.rotato.ui.HomeViewModel
import com.chrisalvis.rotato.ui.NowScreen
import com.chrisalvis.rotato.ui.MalViewModel
import com.chrisalvis.rotato.ui.SettingsScreen
import com.chrisalvis.rotato.ui.ScheduleScreen
import com.chrisalvis.rotato.ui.SetupScreen
import com.chrisalvis.rotato.ui.SourceHealthScreen
import com.chrisalvis.rotato.ui.StatsScreen
import com.chrisalvis.rotato.ui.SwipeScreen
import com.chrisalvis.rotato.ui.TasteScreen
import com.chrisalvis.rotato.ui.TasteViewModel
import com.chrisalvis.rotato.ui.theme.RotatoTheme
import com.chrisalvis.rotato.ui.theme.ThemeMode
import com.chrisalvis.rotato.worker.ScheduleReceiver

class MainActivity : AppCompatActivity() {

    private lateinit var malViewModelRef: MalViewModel
    private val _pendingNavigate = mutableStateOf<String?>(null)
    private val _pendingSharedImages = mutableStateOf<List<Uri>>(emptyList())
    private val _pendingMalCode = mutableStateOf<String?>(null)

    /** Gallery saves on Android 8–9 ask through [LegacyStoragePermission]; the user then taps save again. */
    private val legacyStorageLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Toast.makeText(
            this,
            if (granted) "Storage access allowed, tap save again" else "Saving to the gallery needs storage access",
            Toast.LENGTH_SHORT,
        ).show()
    }

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    /** Volume up while a video with sound controls is on screen unmutes it, like other video apps. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP &&
            com.chrisalvis.rotato.ui.VideoMuteState.onScreen > 0 &&
            com.chrisalvis.rotato.ui.VideoMuteState.muted
        ) {
            com.chrisalvis.rotato.ui.VideoMuteState.muted = false
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only consume the launch intent once. Folding/unfolding (or rotating) recreates the
        // activity with the same intent, which would otherwise re-show the share dialog the
        // user already answered and re-run notification navigation.
        if (savedInstanceState == null) {
            _pendingNavigate.value = intent.getStringExtra(ScheduleReceiver.EXTRA_NAVIGATE_TO)
            // Relaunching from Recents replays the original intent; a share or OAuth code in it
            // was already handled (or is stale), so only act on it for a fresh launch.
            val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
            if (!fromHistory) {
                _pendingSharedImages.value = extractSharedImages(intent)
                // The MAL OAuth redirect can cold-start the activity (e.g. the process was killed
                // while the browser was open); onNewIntent never sees it in that case.
                _pendingMalCode.value = malCallbackCode(intent)
            }
        } else {
            // Keep a share/navigation the user hasn't acted on yet across the recreation.
            _pendingNavigate.value = savedInstanceState.getString(STATE_PENDING_NAV)
            _pendingSharedImages.value = BundleCompat.getParcelableArrayList(
                savedInstanceState, STATE_PENDING_SHARED, Uri::class.java
            ) ?: emptyList()
            _pendingMalCode.value = savedInstanceState.getString(STATE_PENDING_MAL_CODE)
        }
        setContent {
            LaunchedEffect(Unit) {
                LegacyStoragePermission.requests.collect {
                    legacyStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
            val themePrefs = remember { RotatoPreferences(applicationContext) }
            val themeMode by themePrefs.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val dynamicColor by themePrefs.dynamicColor.collectAsStateWithLifecycle(initialValue = true)
            val nsfwHidden by themePrefs.nsfwHidden.collectAsStateWithLifecycle(initialValue = false)
            androidx.compose.runtime.CompositionLocalProvider(com.chrisalvis.rotato.ui.LocalNsfwHidden provides nsfwHidden) {
            RotatoTheme(themeMode = themeMode, dynamicColor = dynamicColor) {
                val rotatoPrefs = remember { RotatoPreferences(applicationContext) }
                val setupDone by rotatoPrefs.setupDone.collectAsStateWithLifecycle(initialValue = null)

                // Migration: if user upgraded from pre-store-first build, auto-install bundled plugins
                val pluginRepo = remember { PluginRepository(applicationContext) }
                LaunchedEffect(setupDone) {
                    if (setupDone == true) {
                        pluginRepo.autoMigrateIfNeeded()
                        pluginRepo.upgradeBundledIfNewer()
                    }
                }

                if (setupDone == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            CircularProgressIndicator(strokeWidth = 2.dp)
                        }
                    }
                    return@RotatoTheme
                }

                val homeViewModel: HomeViewModel = viewModel()
                val brainrotViewModel: BrainrotViewModel = viewModel()
                val malViewModel: MalViewModel = viewModel()
                val tasteViewModel: TasteViewModel = viewModel()
                malViewModelRef = malViewModel
                val pendingMalCode = _pendingMalCode.value
                LaunchedEffect(pendingMalCode) {
                    val code = pendingMalCode ?: return@LaunchedEffect
                    malViewModel.handleCallback(code)
                    _pendingMalCode.value = null
                }
                val navController = rememberNavController()

                com.chrisalvis.rotato.ui.TastePromptHost()

                val pendingShared = _pendingSharedImages.value
                if (pendingShared.isNotEmpty() && setupDone == true) {
                    SharedImageDialog(
                        count = pendingShared.size,
                        onAddToLibrary = {
                            homeViewModel.addImages(pendingShared)
                            _pendingSharedImages.value = emptyList()
                        },
                        onDismiss = { _pendingSharedImages.value = emptyList() }
                    )
                }

                val navBackStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = navBackStackEntry?.destination?.route

                // Tabs: 0 Wallpaper ("now"), 1 Discover, 2 Saved ("home"), 3 Settings. Every
                // screen that belongs to Settings lights its tab, wherever it was opened from.
                // Rotation settings and Schedule also open from the Wallpaper tab's rotation
                // card; then they belong to that tab, not Settings.
                val openedFromNow = navBackStackEntry != null &&
                    runCatching { navController.getBackStackEntry("now") }.isSuccess
                val selectedTab = when (currentRoute) {
                    "now" -> 0
                    "home", "browse" -> 2
                    "settings_rotation_wallpaper", "schedule" -> if (openedFromNow) 0 else 3
                    "settings", "sources", "plugin_store", "stats", "source_health",
                    "settings_nsfw_privacy", "settings_discover_sources",
                    "settings_integrations", "settings_about_data", "settings_tools" -> 3
                    // Taste opens from Discover and from Settings; follow where it came from.
                    "taste" -> if (navController.previousBackStackEntry?.destination?.route?.startsWith("settings") == true) 3 else 1
                    else -> 1
                }

                // Collect every state up front, unconditionally. These used to sit inside the
                // short-circuit && / || below, so opening a route without the bottom bar skipped
                // the collect calls, shifted the slot table, and crashed recomposition with a
                // ClassCastException (Sources, Manage Sources, Source Health, App Tour).
                val discoverSelectedItem by brainrotViewModel.selectedItem.collectAsStateWithLifecycle()
                val discoverViewMode by brainrotViewModel.viewMode.collectAsStateWithLifecycle()
                val besideGrid = com.chrisalvis.rotato.ui.viewerBesideGrid()
                val showBottomBar = currentRoute !in setOf("sources", "source_health", "setup", "onboarding", "plugin_store")
                    && (discoverSelectedItem == null ||
                        // Unfolded grid: the viewer opens beside the grid, so the tabs stay.
                        (besideGrid &&
                            (discoverViewMode == com.chrisalvis.rotato.ui.DiscoverViewMode.GRID ||
                                discoverViewMode == com.chrisalvis.rotato.ui.DiscoverViewMode.COMPACT) &&
                            currentRoute == "discover"))

                // Handle navigation from notifications, shortcuts, or schedule receiver
                val pendingNav = _pendingNavigate.value
                LaunchedEffect(pendingNav, setupDone) {
                    val route = pendingNav ?: return@LaunchedEffect
                    // The activity is exported, so the extra can be anything: unknown routes would
                    // crash navigate().
                    if (route !in EXTERNAL_NAV_ROUTES) {
                        _pendingNavigate.value = null
                        return@LaunchedEffect
                    }
                    // Hold it until onboarding is finished; setupDone flipping re-runs this.
                    if (setupDone != true) return@LaunchedEffect
                    navController.navigate(route) {
                        popUpTo("discover") { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                    _pendingNavigate.value = null
                }

                // Unfolded foldables / tablets get a side rail instead of a stretched bottom bar.
                val useNavRail = LocalConfiguration.current.screenWidthDp >= 600
                val navTabs = listOf(
                    NavTab("now", "Wallpaper", Icons.Default.Smartphone),
                    NavTab("discover", "Discover", Icons.Default.AutoAwesome),
                    NavTab("home", "Saved", Icons.Default.BookmarkBorder),
                    NavTab("settings", "Settings", Icons.Default.Settings),
                )
                val onTabSelected: (Int) -> Unit = { index ->
                    val route = navTabs[index].route
                    if (route == "home") homeViewModel.refreshFromFeeds()
                    // Tapping the tab you're in from a screen pushed on it (e.g. a Settings
                    // category) goes back to the tab itself.
                    // Also when the tab's root sits lower on the back stack (e.g. Wallpaper →
                    // Rotation settings → Schedule): navigate() with restoreState would just
                    // restore that same stack and leave you where you were.
                    val tabRootOnStack = runCatching { navController.getBackStackEntry(route) }.isSuccess
                    val backToTabRoot = currentRoute != route &&
                        (selectedTab == index || tabRootOnStack) &&
                        navController.popBackStack(route, inclusive = false)
                    if (!backToTabRoot) navController.navigate(route) {
                        if (route == "discover") {
                            popUpTo("discover") { inclusive = false }
                        } else {
                            popUpTo("discover") { saveState = true }
                            restoreState = true
                        }
                        launchSingleTop = true
                    }
                }

                // Unfolded: Settings keeps its category list beside the open category.
                val settingsTwoPane = LocalConfiguration.current.screenWidthDp >= 700
                val openSettingsCategory: (String) -> Unit = { route ->
                    navController.navigate(route) {
                        // Swap the right pane instead of stacking categories on the back stack.
                        if (settingsTwoPane) popUpTo("settings")
                        launchSingleTop = true
                    }
                }
                val settingsList: @Composable (Modifier) -> Unit = { paneModifier ->
                    SettingsScreen(
                        onNavigateToRotationWallpaper = { openSettingsCategory("settings_rotation_wallpaper") },
                        onNavigateToNsfwPrivacy = { openSettingsCategory("settings_nsfw_privacy") },
                        onNavigateToDiscoverSources = { openSettingsCategory("settings_discover_sources") },
                        onNavigateToIntegrations = { openSettingsCategory("settings_integrations") },
                        onNavigateToAboutData = { openSettingsCategory("settings_about_data") },
                        onNavigateToTools = { openSettingsCategory("settings_tools") },
                        onNavigateToTaste = { tasteViewModel.openOnLearned = false; navController.navigate("taste") },
                        modifier = paneModifier,
                    )
                }

                Row(modifier = Modifier.fillMaxSize()) {
                    if (showBottomBar && useNavRail) {
                        NavigationRail {
                            Spacer(Modifier.weight(1f))
                            navTabs.forEachIndexed { index, tab ->
                                NavigationRailItem(
                                    selected = selectedTab == index,
                                    onClick = { onTabSelected(index) },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = { Text(tab.label) }
                                )
                            }
                            Spacer(Modifier.weight(1f))
                        }
                    }
                    Scaffold(
                        modifier = Modifier.weight(1f),
                        contentWindowInsets = WindowInsets(0),
                        bottomBar = {
                            if (showBottomBar && !useNavRail) {
                                NavigationBar {
                                    navTabs.forEachIndexed { index, tab ->
                                        NavigationBarItem(
                                            selected = selectedTab == index,
                                            onClick = { onTabSelected(index) },
                                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                                            label = { Text(tab.label) }
                                        )
                                    }
                                }
                            }
                        }
                    ) { paddingValues ->
                      Box(Modifier.fillMaxSize()) {
                        NavHost(
                            navController = navController,
                            startDestination = if (setupDone == true) "discover" else "setup",
                            // Quick fades: the default 700ms crossfade left the old page's header
                            // showing through while the new page's top bar slowly faded over it.
                            enterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) },
                            exitTransition = { androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) },
                            popEnterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) },
                            popExitTransition = { androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(paddingValues)
                                // The rail already pads for the start-side system bar (3-button
                                // nav in landscape); without this every screen padded it again.
                                .then(
                                    if (showBottomBar && useNavRail) {
                                        Modifier.consumeWindowInsets(
                                            WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
                                        )
                                    } else Modifier
                                )
                        ) {
                            composable("setup") {
                                SetupScreen(
                                    onSetupComplete = {
                                        navController.navigate("discover") {
                                            popUpTo("setup") { inclusive = true }
                                        }
                                    }
                                )
                            }
                            composable("onboarding") {
                                SetupScreen(
                                    onSetupComplete = { navController.popBackStack() }
                                )
                            }
                            composable("discover") {
                                BrainrotScreen(
                                    externalViewModel = brainrotViewModel,
                                    onNavigateToSettings = { onTabSelected(navTabs.indexOfFirst { it.route == "settings" }) },
                                    onNavigateToSources = { navController.navigate("sources") },
                                    onNavigateToTaste = { tasteViewModel.openOnLearned = false; navController.navigate("taste") },
                                    onNavigateToSwipe = { navController.navigate("swipe") { launchSingleTop = true } },
                                )
                            }
                            // Saved: collections, with In rotation as the first card.
                            composable("home") {
                                HomeScreen(
                                    viewModel = homeViewModel,
                                    onBrowseFeed = { navController.navigate("browse") },
                                    onGoToDiscover = { onTabSelected(1) },
                                    onSearchDiscover = { tag ->
                                        brainrotViewModel.searchByTag(tag)
                                        onTabSelected(1)
                                    },
                                )
                            }
                            composable("now") {
                                val lists by homeViewModel.collections.collectAsStateWithLifecycle()
                                NowScreen(
                                    viewModel = homeViewModel,
                                    collections = lists,
                                    onGoToDiscover = { onTabSelected(navTabs.indexOfFirst { it.route == "discover" }) },
                                    onOpenSchedule = { navController.navigate("schedule") },
                                    onOpenRotationSettings = { navController.navigate("settings_rotation_wallpaper") },
                                )
                            }
                            composable("settings") {
                                if (settingsTwoPane) {
                                    SettingsPanes(twoPane = true, list = settingsList) {
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            Text(
                                                "Choose a category",
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                } else {
                                    settingsList(Modifier)
                                }
                            }
                            composable("settings_rotation_wallpaper") {
                                // Opened from the Wallpaper tab it stands alone: a Settings list
                                // beside it would push categories onto the Wallpaper tab's stack.
                                SettingsPanes(settingsTwoPane && !openedFromNow, settingsList) {
                                    RotationWallpaperSettingsScreen(
                                        viewModel = homeViewModel,
                                        onNavigateBack = { navController.popBackStack() },
                                        onNavigateToSchedule = { navController.navigate("schedule") },
                                    )
                                }
                            }
                            composable("settings_nsfw_privacy") {
                                SettingsPanes(settingsTwoPane, settingsList) {
                                    NsfwPrivacySettingsScreen(
                                        viewModel = homeViewModel,
                                        onNavigateBack = { navController.popBackStack() },
                                    )
                                }
                            }
                            composable("settings_discover_sources") {
                                SettingsPanes(settingsTwoPane, settingsList) {
                                    DiscoverSourcesSettingsScreen(
                                        viewModel = homeViewModel,
                                        onNavigateBack = { navController.popBackStack() },
                                        onNavigateToSources = { navController.navigate("sources") },
                                    )
                                }
                            }
                            composable("settings_integrations") {
                                SettingsPanes(settingsTwoPane, settingsList) {
                                    IntegrationsSettingsScreen(
                                        malViewModel = malViewModel,
                                        onNavigateBack = { navController.popBackStack() },
                                    )
                                }
                            }
                            composable("settings_tools") {
                                SettingsPanes(settingsTwoPane, settingsList) {
                                    ToolsScreen(onNavigateBack = { navController.popBackStack() })
                                }
                            }
                            composable("settings_about_data") {
                                SettingsPanes(settingsTwoPane, settingsList) {
                                    AboutDataSettingsScreen(
                                        viewModel = homeViewModel,
                                        onNavigateBack = { navController.popBackStack() },
                                        onNavigateToStats = { navController.navigate("stats") },
                                        onNavigateToSourceHealth = { navController.navigate("source_health") },
                                        onShowOnboarding = { navController.navigate("onboarding") },
                                    )
                                }
                            }
                            composable("sources") {
                                LocalSourcesScreen(
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToPluginStore = { navController.navigate("plugin_store") }
                                )
                            }
                            composable("plugin_store") {
                                PluginStoreScreen(onNavigateBack = { navController.popBackStack() })
                            }
                            composable("schedule") {
                                ScheduleScreen(onNavigateBack = { navController.popBackStack() })
                            }
                            composable("stats") {
                                StatsScreen(onNavigateBack = { navController.popBackStack() })
                            }
                            composable("source_health") {
                                SourceHealthScreen(
                                    brainrotViewModel = brainrotViewModel,
                                    onBack = { navController.popBackStack() },
                                )
                            }
                            composable("browse") {
                                BrowseScreen(
                                    onGoToDiscover = { navController.navigate("discover") },
                                    onSearchDiscover = { tag ->
                                        brainrotViewModel.searchByTag(tag)
                                        navController.navigate("discover") { launchSingleTop = true }
                                    },
                                )
                            }
                            composable("taste") {
                                TasteScreen(
                                    vm = tasteViewModel,
                                    onNavigateBack = { navController.popBackStack() },
                                    // Back to the Swipe screen if that's where this was opened from.
                                    onOpenSwipe = { if (!navController.popBackStack("swipe", inclusive = false)) navController.navigate("swipe") },
                                )
                            }
                            composable("swipe") {
                                val lists by brainrotViewModel.lists.collectAsStateWithLifecycle()
                                SwipeScreen(
                                    lists = lists,
                                    onSave = { wp, list ->
                                        if (list != null) brainrotViewModel.addToList(list.id, wp, askWhy = false)
                                        else brainrotViewModel.createList("Favorites") { brainrotViewModel.addToList(it.id, wp, listNameHint = it.name, askWhy = false) }
                                    },
                                    onOpenLearned = { tasteViewModel.openOnLearned = true; navController.navigate("taste") { launchSingleTop = true } },
                                    onOpenSources = { navController.navigate("sources") },
                                    onNavigateBack = { navController.popBackStack() },
                                )
                            }
                        }
                        if (showBottomBar) {
                            FirstRunTourOverlay(
                                route = currentRoute,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(paddingValues),
                            )
                        }
                      }
                    }
                }
              }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_NAV, _pendingNavigate.value)
        outState.putParcelableArrayList(STATE_PENDING_SHARED, ArrayList(_pendingSharedImages.value))
        outState.putString(STATE_PENDING_MAL_CODE, _pendingMalCode.value)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = intent.data
        if (uri?.scheme == "rotato" && uri.host == "callback") {
            val code = malCallbackCode(intent) ?: return
            if (::malViewModelRef.isInitialized) {
                malViewModelRef.handleCallback(code)
            } else {
                // Still on the splash/setup gate; handled once the ViewModel exists.
                _pendingMalCode.value = code
            }
            return
        }
        intent.getStringExtra(ScheduleReceiver.EXTRA_NAVIGATE_TO)?.let {
            _pendingNavigate.value = it
        }
        val shared = extractSharedImages(intent)
        if (shared.isNotEmpty()) {
            _pendingSharedImages.value = shared
        }
    }

    private fun malCallbackCode(intent: Intent): String? {
        val uri = intent.data ?: return null
        if (uri.scheme != "rotato" || uri.host != "callback") return null
        return uri.getQueryParameter("code")
    }

    private fun extractSharedImages(intent: Intent): List<Uri> {
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
            }
            else -> emptyList()
        }
    }
}

private const val STATE_PENDING_NAV = "pending_nav"

/** Routes an external navigate_to extra (shortcuts, notifications) may open. */
private val EXTERNAL_NAV_ROUTES = setOf(
    "discover", "home", "now", "settings", "browse", "taste", "schedule", "stats", "source_health",
    "sources", "plugin_store", "settings_rotation_wallpaper", "settings_nsfw_privacy",
    "settings_discover_sources", "settings_integrations", "settings_tools", "settings_about_data",
)
private const val STATE_PENDING_SHARED = "pending_shared"
private const val STATE_PENDING_MAL_CODE = "pending_mal_code"

/** Single pane: just [detail]. Two panes: the Settings category list beside [detail]. */
@Composable
private fun SettingsPanes(
    twoPane: Boolean,
    list: @Composable (Modifier) -> Unit,
    detail: @Composable () -> Unit,
) {
    if (!twoPane) {
        detail()
        return
    }
    Row(modifier = Modifier.fillMaxSize()) {
        list(Modifier.weight(0.4f))
        VerticalDivider()
        Box(modifier = Modifier.weight(0.6f)) { detail() }
    }
}

private data class NavTab(val route: String, val label: String, val icon: ImageVector)

@Composable
private fun SharedImageDialog(
    count: Int,
    onAddToLibrary: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to Rotato") },
        text = {
            Text(
                if (count == 1) "Add this image to your rotation library?"
                else "Add $count images to your rotation library?"
            )
        },
        confirmButton = {
            TextButton(onClick = onAddToLibrary) { Text("Add to Library") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

