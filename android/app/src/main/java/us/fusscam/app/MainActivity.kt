package us.fusscam.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.LiveWatcher
import us.fusscam.app.data.SessionStore
import us.fusscam.app.data.UserProfile
import us.fusscam.app.data.WallSource
import us.fusscam.app.data.WallStateLogic
import us.fusscam.app.ui.AccountScreen
import us.fusscam.app.ui.CamerasScreen
import us.fusscam.app.ui.FussCamTheme
import us.fusscam.app.ui.LanRtspScreen
import us.fusscam.app.ui.ShareScreen
import us.fusscam.app.ui.SignInScreen
import us.fusscam.app.ui.WallPlayerScreen

class MainActivity : ComponentActivity() {
    private val deepLinkState = mutableStateOf<Pair<String, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        captureDeepLink(intent)

        val store = SessionStore(applicationContext)
        val api = FussCamApi(store)

        setContent {
            FussCamTheme {
                FussCamRootApp(
                    store = store,
                    api = api,
                    pendingDeepLink = deepLinkState.value,
                    onClearDeepLink = { deepLinkState.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureDeepLink(intent)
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
    pendingDeepLink: Pair<String, String>?,
    onClearDeepLink: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var profile by remember { mutableStateOf<UserProfile?>(null) }
    var cameras by remember { mutableStateOf<List<CameraItem>>(emptyList()) }
    var watchers by remember { mutableStateOf<List<LiveWatcher>>(emptyList()) }
    var lanProfiles by remember { mutableStateOf(store.loadLanProfiles()) }
    var loadingCams by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var offlineLanMode by remember { mutableStateOf(false) }
    var activeWallSources by remember { mutableStateOf<List<WallSource>?>(null) }

    fun toast(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    fun refreshCloud() {
        if (store.token.isBlank()) return
        scope.launch {
            loadingCams = true
            runCatching {
                val me = api.getMe()
                val cams = api.listCameras()
                val watch = if (cams.any { it.role == "owner" }) {
                    runCatching { api.listWatchers() }.getOrDefault(emptyList())
                } else emptyList()
                Triple(me, cams, watch)
            }.onSuccess { (me, cams, watch) ->
                profile = me
                cameras = cams
                watchers = watch
            }.onFailure { err ->
                if (err.message?.contains("401") == true) {
                    store.clearSession()
                    profile = null
                }
            }
            loadingCams = false
        }
    }

    LaunchedEffect(Unit) {
        if (store.token.isNotBlank()) refreshCloud()
    }

    // Active Full-Screen / Multi-Camera Wall Player takes over the whole window cleanly
    val wallSources = activeWallSources
    if (wallSources != null) {
        WallPlayerScreen(
            api = api,
            sources = wallSources,
            initialLayout = store.wallLayout,
            initialAspect = store.aspectMode,
            onAspectChanged = { store.aspectMode = it },
            onLayoutChanged = { store.wallLayout = it },
            onExit = { activeWallSources = null },
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (profile != null) {
                NavigationBar {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0; refreshCloud() },
                        icon = { Icon(Icons.Default.Videocam, contentDescription = null) },
                        label = { Text("Cameras") },
                    )
                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = { Icon(Icons.Default.GridView, contentDescription = null) },
                        label = { Text("LAN Wall") },
                    )
                    NavigationBarItem(
                        selected = tab == 2,
                        onClick = { tab = 2 },
                        icon = { Icon(Icons.Default.Share, contentDescription = null) },
                        label = { Text("Share") },
                    )
                    NavigationBarItem(
                        selected = tab == 3,
                        onClick = { tab = 3; refreshCloud() },
                        icon = { Icon(Icons.Default.Person, contentDescription = null) },
                        label = { Text("Account") },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val me = profile
            when {
                me == null && offlineLanMode -> {
                    BackHandler { offlineLanMode = false }
                    LanRtspScreen(
                        profiles = lanProfiles,
                        onSaveProfiles = {
                            lanProfiles = it
                            store.saveLanProfiles(it)
                        },
                        onLaunchWall = { list ->
                            activeWallSources = list.map { WallSource.LocalRtsp(it) }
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
                            activeWallSources = cameras.filter { it.supportsWebRtc }.map { WallSource.CloudWebRtc(it) }
                        },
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
                            activeWallSources = list.map { WallSource.LocalRtsp(it) }
                        },
                    )
                }
                tab == 2 -> {
                    ShareScreen(
                        api = api,
                        ownedCameras = cameras.filter { it.role == "owner" },
                        onMessage = ::toast,
                    )
                }
                else -> {
                    AccountScreen(
                        profile = me,
                        store = store,
                        onSignOut = {
                            store.clearSession()
                            profile = null
                            cameras = emptyList()
                            watchers = emptyList()
                            tab = 0
                        },
                        onMessage = ::toast,
                    )
                }
            }
        }
    }
}
