package us.fusscam.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch
import us.fusscam.app.data.ApiException
import us.fusscam.app.data.AuthProtocol
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.LiveWatcher
import us.fusscam.app.data.RootScreen
import us.fusscam.app.data.SessionRestore
import us.fusscam.app.data.SessionStore
import us.fusscam.app.data.UserProfile
import us.fusscam.app.data.WallSource
import us.fusscam.app.data.WallStateLogic
import us.fusscam.app.ui.AccountScreen
import us.fusscam.app.ui.AppleSegmentedBar
import us.fusscam.app.ui.AppleTopBar
import us.fusscam.app.ui.CamerasScreen
import us.fusscam.app.ui.FussCamTheme
import us.fusscam.app.ui.LanRtspScreen
import us.fusscam.app.ui.LocalApplePalette
import us.fusscam.app.ui.SessionRestoreScreen
import us.fusscam.app.ui.ShareScreen
import us.fusscam.app.ui.SignInScreen
import us.fusscam.app.ui.WallPlayerScreen

class MainActivity : ComponentActivity() {
    private val deepLinkState = mutableStateOf<Pair<String, String>?>(null)
    private var sessionStore: SessionStore? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        captureDeepLink(intent)

        val store = SessionStore(applicationContext)
        sessionStore = store
        applyDebugExtras(intent)
        val api = FussCamApi(store)

        setContent {
            var themeMode by remember { mutableStateOf(store.themeMode) }
            val sysDark = isSystemInDarkTheme()
            val effectiveDark = when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> sysDark
            }
            FussCamTheme(themeMode = themeMode) {
                FussCamRootApp(
                    store = store,
                    api = api,
                    isDark = effectiveDark,
                    onToggleTheme = {
                        val next = if (effectiveDark) "light" else "dark"
                        themeMode = next
                        store.themeMode = next
                    },
                    pendingDeepLink = deepLinkState.value,
                    onClearDeepLink = { deepLinkState.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureDeepLink(intent)
        applyDebugExtras(intent)
    }

    /**
     * Debug builds only; release builds ignore both.
     * `--ez debug_expire_token true` makes the saved session look expired, so that the silent renewal can be
     * drilled on a real device without waiting a day.
     * `--ez debug_break_device_key true` also makes this device's key one the server has never seen, so that
     * the renewal is refused for good: the drill for "day 30" and for a device signed out from elsewhere.
     */
    private fun applyDebugExtras(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val store = sessionStore ?: return
        if (intent == null || store.token.isBlank()) return
        if (intent.getBooleanExtra("debug_expire_token", false)) {
            store.token = "v1.expired.debug"
        }
        if (intent.getBooleanExtra("debug_break_device_key", false) && store.deviceKeyId.isNotBlank()) {
            store.deviceKeyId = "0".repeat(32)
        }
    }

    private fun captureDeepLink(intent: Intent?) {
        val uriStr = intent?.dataString ?: return
        val (kind, code) = WallStateLogic.parseQrCode(uriStr)
        if (kind == "claim" || kind == "share") {
            deepLinkState.value = kind to code
        }
    }
}

@Composable
private fun FussCamRootApp(
    store: SessionStore,
    api: FussCamApi,
    isDark: Boolean,
    onToggleTheme: () -> Unit,
    pendingDeepLink: Pair<String, String>?,
    onClearDeepLink: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val palette = LocalApplePalette.current

    var profile by remember { mutableStateOf<UserProfile?>(null) }
    var cameras by remember { mutableStateOf<List<CameraItem>>(emptyList()) }
    var watchers by remember { mutableStateOf<List<LiveWatcher>>(emptyList()) }
    var lanProfiles by remember { mutableStateOf(store.loadLanProfiles()) }
    var loadingCams by remember { mutableStateOf(false) }
    // Why the profile could not be loaded although a session is saved; null while there is nothing to report.
    var cloudLoadError by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableIntStateOf(0) }
    var offlineLanMode by remember { mutableStateOf(false) }
    var activeWallSources by remember { mutableStateOf<List<WallSource>?>(null) }
    // Watched, unlike the saved token itself: when the session is cleared while no profile is loaded (a refusal
    // at start, or Sign Out on the reconnect screen) nothing else changes that would redraw the root screen.
    val hasStoredSession by api.hasSession.collectAsState()

    fun toast(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    fun showSignedOut() {
        profile = null
        cameras = emptyList()
        watchers = emptyList()
        cloudLoadError = null
        tab = 0
    }

    fun handleUnauthorized() {
        // Renewal has already been tried by the time a 401 reaches the screens: this session is over.
        api.clearLocalSession()
        showSignedOut()
        activeWallSources = null
        toast("Session expired — please sign in again")
    }

    fun refreshCloud() {
        if (store.token.isBlank()) return
        scope.launch {
            loadingCams = true
            runCatching {
                val me = api.getMe()
                val cams = api.listCameras()
                val watch = if (cams.any { it.role == "owner" }) {
                    try {
                        api.listWatchers()
                    } catch (e: ApiException) {
                        if (e.statusCode == 401) throw e
                        emptyList()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                } else emptyList()
                Triple(me, cams, watch)
            }.onSuccess { (me, cams, watch) ->
                // Signed out while this was on its way: there is no session left to show a profile for, and
                // showing one would bring the signed-in screens back with nothing behind them.
                if (!api.hasSession.value) return@onSuccess
                profile = me
                cameras = cams
                watchers = watch
                cloudLoadError = null
            }.onFailure { err ->
                // Likewise: after a sign-out, a refused call is the sign-out itself, not an expired session.
                if (!api.hasSession.value) return@onFailure
                if (err is ApiException && err.statusCode == 401) {
                    handleUnauthorized()
                } else if (profile == null) {
                    // Still signed in; the server just could not be reached. The reconnect screen says so.
                    cloudLoadError = AuthProtocol.describe(err, "Could not reach Fuss-Cam")
                }
            }
            loadingCams = false
        }
    }

    // Nothing is loaded from here at start. With a saved session the reconnect screen is the first thing shown,
    // and it starts the load (SessionRestoreScreen): one place, so the profile is never loaded twice at start.

    val wallSources = activeWallSources
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? ComponentActivity)?.window ?: return@SideEffect
        val ctrl = WindowCompat.getInsetsController(window, view)
        val lightBars = !isDark && (wallSources == null || wallSources.isEmpty())
        ctrl.isAppearanceLightStatusBars = lightBars
        ctrl.isAppearanceLightNavigationBars = lightBars
    }

    if (wallSources != null && wallSources.isNotEmpty()) {
        WallPlayerScreen(
            api = api,
            sources = wallSources,
            initialLayout = store.wallLayout,
            initialAspect = store.aspectMode,
            onAspectChanged = { store.aspectMode = it },
            onLayoutChanged = { store.wallLayout = it },
            onUnauthorized = ::handleUnauthorized,
            onExit = { activeWallSources = null },
        )
        return
    }

    val me = profile
    val rootScreen = SessionRestore.screenFor(
        hasProfile = me != null,
        hasStoredSession = hasStoredSession,
        offlineLanMode = offlineLanMode,
    )
    val badgeText = when {
        me == null && offlineLanMode -> "LAN RTSP"
        me == null -> "Zero-PII"
        me.isVip -> "VIP · ${(me.remainingSecToday + 59) / 60}m"
        else -> "P2P"
    }
    val badgeColor = when {
        me == null && offlineLanMode -> palette.accent
        me != null && me.isVip -> palette.purple
        else -> palette.green
    }

    Scaffold(
        containerColor = palette.canvas,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            AppleTopBar(
                badgeText = badgeText,
                badgeColor = badgeColor,
                isDark = isDark,
                onToggleTheme = onToggleTheme,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .padding(innerPadding)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (me != null) {
                AppleSegmentedBar(
                    items = listOf("Cameras", "LAN Wall", "Share", "Account"),
                    selectedIndex = tab,
                    onSelect = { idx ->
                        tab = idx
                        if (idx == 0 || idx == 3) refreshCloud()
                    },
                    modifier = Modifier
                        .widthIn(max = 760.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
            ) {
                when {
                    me == null && rootScreen == RootScreen.LAN -> {
                        BackHandler { offlineLanMode = false }
                        LanRtspScreen(
                            profiles = lanProfiles,
                            onSaveProfiles = {
                                lanProfiles = it
                                store.saveLanProfiles(it)
                            },
                            onLaunchWall = { list ->
                                if (list.isEmpty()) {
                                    toast("Add at least one LAN RTSP camera first")
                                } else {
                                    activeWallSources = list.map { WallSource.LocalRtsp(it) }
                                }
                            },
                            onBackToSignIn = { offlineLanMode = false },
                        )
                    }
                    me == null && rootScreen == RootScreen.RESTORING -> {
                        SessionRestoreScreen(
                            loading = loadingCams,
                            error = cloudLoadError,
                            onRetry = ::refreshCloud,
                            onOpenOfflineLanWall = { offlineLanMode = true },
                            onSignOut = {
                                scope.launch {
                                    api.signOut()
                                    showSignedOut()
                                }
                            },
                        )
                    }
                    me == null -> {
                        SignInScreen(
                            api = api,
                            onSignedIn = { p ->
                                profile = p
                                offlineLanMode = false
                                refreshCloud()
                            },
                            onOpenOfflineLanWall = { offlineLanMode = true },
                        )
                    }
                    tab == 0 -> {
                        CamerasScreen(
                            api = api,
                            cameras = cameras,
                            watchers = watchers,
                            loading = loadingCams,
                            pendingDeepLinkCode = pendingDeepLink,
                            onClearDeepLink = onClearDeepLink,
                            onRefresh = { refreshCloud() },
                            onWatchCamera = { cam ->
                                activeWallSources = listOf(WallSource.CloudWebRtc(cam))
                            },
                            onWatchAllWall = {
                                val eligible = cameras.filter { it.supportsWebRtc }
                                if (eligible.isEmpty()) {
                                    toast("No WebRTC cameras available")
                                } else {
                                    activeWallSources = eligible.map { WallSource.CloudWebRtc(it) }
                                }
                            },
                            onUnauthorized = ::handleUnauthorized,
                            onMessage = ::toast,
                        )
                    }
                    tab == 1 -> {
                        LanRtspScreen(
                            profiles = lanProfiles,
                            onSaveProfiles = {
                                lanProfiles = it
                                store.saveLanProfiles(it)
                            },
                            onLaunchWall = { list ->
                                if (list.isEmpty()) {
                                    toast("Add at least one LAN RTSP camera first")
                                } else {
                                    activeWallSources = list.map { WallSource.LocalRtsp(it) }
                                }
                            },
                        )
                    }
                    tab == 2 -> {
                        ShareScreen(
                            api = api,
                            ownedCameras = cameras.filter { it.role == "owner" },
                            onUnauthorized = ::handleUnauthorized,
                            onMessage = ::toast,
                        )
                    }
                    else -> {
                        AccountScreen(
                            profile = me,
                            store = store,
                            api = api,
                            onSignOut = {
                                scope.launch {
                                    api.signOut()
                                    showSignedOut()
                                }
                            },
                            onSignedOutEverywhere = { message ->
                                showSignedOut()
                                toast(message)
                            },
                            onUnauthorized = ::handleUnauthorized,
                            onMessage = ::toast,
                        )
                    }
                }
            }
        }
    }
}
