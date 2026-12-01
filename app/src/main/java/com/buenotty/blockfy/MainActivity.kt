package com.buenotty.blockfy

import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.buenotty.blockfy.feature_accessibility.ServiceHealth
import com.buenotty.blockfy.feature_preferences.ui.composables.isAccessibilityGranted
import kotlinx.coroutines.delay
import com.buenotty.blockfy.feature_setup.SetupScreen
import com.buenotty.blockfy.feature_whatsnew.WhatsNewHost
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.buenotty.blockfy.feature_onboarding.NoticeScreen
import com.buenotty.blockfy.feature_preferences.OverviewViewModel
import com.buenotty.blockfy.navigation.AppNavigation
import com.buenotty.blockfy.feature_progress.ui.AppHeader
import com.buenotty.blockfy.feature_progress.ui.JourneyBanner
import com.buenotty.blockfy.navigation.Screen
import com.buenotty.blockfy.ui.theme.BlockfyTheme
import org.koin.androidx.compose.koinViewModel

private const val BIND_GRACE_MILLIS = 1_500L

private data class TopLevelTab(val screen: Screen, val label: Int, val icon: ImageVector)

private val TABS = listOf(
    TopLevelTab(Screen.Blocks, R.string.nav_blocks, Icons.Rounded.Shield),
    TopLevelTab(Screen.Journey, R.string.nav_journey, Icons.Rounded.EmojiEvents),
    TopLevelTab(Screen.Concepts, R.string.nav_concepts, Icons.AutoMirrored.Rounded.MenuBook),
    TopLevelTab(Screen.Settings, R.string.nav_settings, Icons.Rounded.Settings)
)

class MainActivity : AppCompatActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onStop() {
        super.onStop()
        // Leaving the app is when the streak or today's numbers may have changed.
        com.buenotty.blockfy.feature_monitor.StreakWidgetProvider.refresh(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val viewModel: OverviewViewModel = koinViewModel()
            val themeSettings by viewModel.appSettings.collectAsState()
            BlockfyTheme(
                darkTheme = when (themeSettings.themeMode) {
                    "DARK" -> true
                    "LIGHT" -> false
                    else -> androidx.compose.foundation.isSystemInDarkTheme()
                }
            ) {
                val loaded by viewModel.isLoaded.collectAsState()
                val settings by viewModel.appSettings.collectAsState()
                val context = LocalContext.current
                // The system's list says "on" even after it kills the service, so the live health
                // also needs the service to have bound. A short grace lets it bind after a cold start.
                var accessibilityOn by remember { mutableStateOf(context.isAccessibilityGranted()) }
                val bound by ServiceHealth.serviceBound.collectAsState()
                var graceOver by remember { mutableStateOf(false) }
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    accessibilityOn = context.isAccessibilityGranted()
                }
                LaunchedEffect(Unit) {
                    delay(BIND_GRACE_MILLIS)
                    graceOver = true
                }
                val health = ServiceHealth.of(accessibilityOn, bound)

                // Remember that Accessibility was on; finding it off later, with blocks set up, means the
                // user switched it off, which throws today's streak away.
                LaunchedEffect(accessibilityOn, loaded, settings.setupDone) {
                    if (loaded && settings.setupDone) {
                        if (accessibilityOn) viewModel.noteAccessibilityGranted() else viewModel.noteAccessibilityMissing()
                    }
                }

                // Whether setup was already done when the app opened tells a fresh install from an update.
                var setupAtStart by remember { mutableStateOf<Boolean?>(null) }
                LaunchedEffect(loaded) { if (loaded && setupAtStart == null) setupAtStart = settings.setupDone }

                when {
                    // Wait for the stored settings so the notice never flashes for people who
                    // already accepted it.
                    !loaded || (health == ServiceHealth.STALLED && !graceOver) -> Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    )
                    !settings.onboardingDone -> NoticeScreen(onAccept = viewModel::setOnboardingDone)
                    // Accessibility and background running come first. The same screen comes back if
                    // Accessibility is ever found switched off.
                    !settings.setupDone || health != ServiceHealth.RUNNING -> SetupScreen(onFinish = viewModel::setSetupDone)
                    else -> {
                        LaunchedEffect(Unit) { askForNotificationsOnce() }
                        MainScaffold(viewModel)
                        WhatsNewHost(
                            lastSeen = settings.lastSeenVersionCode,
                            freshInstall = setupAtStart == false,
                            onSeen = viewModel::markWhatsNewSeen
                        )
                    }
                }
            }
        }
    }

    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationManagerCompat.from(this).areNotificationsEnabled()
        ) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScaffold(viewModel: OverviewViewModel) {
    val navController = rememberNavController()
    val journeyUi by viewModel.journeyUi.collectAsState()
    val streak by viewModel.streak.collectAsState()
    val currentRoute = navController.currentRoute()
    val currentTab = TABS.firstOrNull { it.screen.route == currentRoute }

    // Detail pages (edit app, read a concept) bring their own top bar and hide the tabs.
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (currentTab != null) {
                Column {
                    // The home screen shows who you are (crest, rank, streak) instead of the app's name.
                    if (currentTab.screen == Screen.Blocks) {
                        AppHeader(ui = journeyUi, streak = streak.current, onOpen = { navController.openTab(Screen.Journey) })
                    } else {
                        TopAppBar(title = { Text(stringResource(currentTab.label)) })
                    }
                    JourneyBanner(viewModel = viewModel, onOpen = { navController.openTab(Screen.Journey) })
                }
            }
        },
        bottomBar = {
            if (currentTab != null) {
                NavigationBar {
                    TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = tab.screen.route == currentRoute,
                            onClick = { navController.openTab(tab.screen) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(stringResource(tab.label)) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        AppNavigation(
            navController = navController,
            viewModel = viewModel,
            modifier = Modifier.padding(padding)
        )
    }
}

private fun NavController.openTab(screen: Screen) {
    navigate(screen.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
private fun NavController.currentRoute(): String? {
    val entry by currentBackStackEntryAsState()
    return entry?.destination?.route
}
