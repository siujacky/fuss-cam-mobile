package us.fusscam.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.fusscam.app.R
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.LiveWatcher
import us.fusscam.app.data.RtspTransport
import us.fusscam.app.data.SessionStore
import us.fusscam.app.data.ShareCreateResult
import us.fusscam.app.data.ShareItem
import us.fusscam.app.data.UserProfile
import us.fusscam.app.data.WallStateLogic

@Composable
fun SignInScreen(
    api: FussCamApi,
    onSignedIn: (UserProfile) -> Unit,
    onOpenOfflineLanWall: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var step by remember { mutableStateOf("email") }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.fusscam_logo),
                    contentDescription = "Fuss-Cam",
                    modifier = Modifier.size(84.dp),
                )
                Text("Sign in to Fuss-Cam", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Passwordless Email + 6-digit OTP · Direct P2P WebRTC · Zero-PII",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )

                if (step == "email") {
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it; errorText = null },
                        label = { Text("Email address") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !busy && email.contains("@"),
                        onClick = {
                            scope.launch {
                                busy = true
                                errorText = null
                                statusText = "Solving Anubis Shield PoW & sending OTP…"
                                runCatching { api.startEmailOtp(email) }
                                    .onSuccess {
                                        step = "otp"
                                        statusText = "6-digit code sent! Check your email."
                                    }
                                    .onFailure { errorText = it.message ?: "Failed to send OTP" }
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                        else Text("Continue with Email OTP", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    OutlinedTextField(
                        value = otpCode,
                        onValueChange = { otpCode = it.filter(Char::isDigit).take(6); errorText = null },
                        label = { Text("6-Digit Verification Code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !busy && otpCode.length == 6,
                        onClick = {
                            scope.launch {
                                busy = true
                                errorText = null
                                statusText = "Verifying code…"
                                runCatching { api.verifyEmailOtp(email, otpCode) }
                                    .onSuccess { profile -> onSignedIn(profile) }
                                    .onFailure { errorText = it.message ?: "Verification failed" }
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                        else Text("Verify & Sign In", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = { step = "email"; otpCode = ""; statusText = null }) {
                        Text("Use a different email")
                    }
                }

                statusText?.let { Text(it, color = AppleGreen, fontSize = 13.sp) }
                errorText?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }

                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onOpenOfflineLanWall,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Local LAN RTSP Wall (No Sign-In)")
                }
            }
        }
    }
}

@Composable
fun CamerasScreen(
    api: FussCamApi,
    cameras: List<CameraItem>,
    watchers: List<LiveWatcher>,
    loading: Boolean,
    pendingDeepLinkCode: Pair<String, String>?,
    onClearDeepLink: () -> Unit,
    onRefresh: () -> Unit,
    onWatchCamera: (CameraItem) -> Unit,
    onWatchAllWall: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var showPairDialog by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var pairCode by remember { mutableStateOf("") }
    var pairLabel by remember { mutableStateOf("") }
    var isShareMode by remember { mutableStateOf(false) }

    LaunchedEffect(pendingDeepLinkCode) {
        if (pendingDeepLinkCode != null) {
            isShareMode = pendingDeepLinkCode.first == "share"
            pairCode = pendingDeepLinkCode.second
            showPairDialog = true
            onClearDeepLink()
        }
    }

    // Auto-refresh watchers every 10s
    LaunchedEffect(cameras) {
        if (cameras.any { it.role == "owner" }) {
            while (true) {
                delay(10_000)
                onRefresh()
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Cameras & NVR", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Direct P2P WebRTC · zero cloud video relay by default",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IconButton(onClick = { showQrScanner = true }) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = "Scan QR")
                    }
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                    FilledTonalButton(onClick = { isShareMode = false; pairCode = ""; showPairDialog = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pair")
                    }
                }
            }
        }

        if (cameras.size > 1) {
            item {
                FilledTonalButton(
                    onClick = onWatchAllWall,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open All ${cameras.size} Cameras on Multi-Tile Wall")
                }
            }
        }

        if (loading && cameras.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        } else if (cameras.isEmpty()) {
            item {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("No Cameras Linked Yet", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Tap Pair or Scan QR to link your OpenWrt CCTV-NVR or standalone camera with an 8-character OTP.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else {
            items(cameras, key = { it.camId }) { cam ->
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(cam.label, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                    if (cam.isNvr) {
                                        PillBadge("NVR", AppleBlue)
                                    }
                                }
                                Text(
                                    "${if (cam.role == "owner") "Owned" else "Shared (${cam.allowedChannels})"} · ${cam.camId.take(10)}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                )
                            }
                            PillBadge(
                                text = if (cam.online) "Live" else "Standby",
                                color = if (cam.online) AppleGreen else Color(0xFF8E8E93),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onWatchCamera(cam) },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (cam.isNvr) "Open NVR (P2P)" else "Watch P2P")
                            }
                            if (cam.role == "owner") {
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            runCatching { api.unlinkCamera(cam.camId) }
                                                .onSuccess { onMessage("Unlinked ${cam.label}"); onRefresh() }
                                                .onFailure { onMessage("Unlink failed: ${it.message}") }
                                        }
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = AppleRed),
                                ) {
                                    Text("Unlink")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Live Viewers ("Who's Watching What")
        if (cameras.any { it.role == "owner" }) {
            item {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Live Viewers", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            PillBadge("${watchers.size} watching", if (watchers.isNotEmpty()) AppleGreen else Color(0xFF8E8E93))
                        }
                        if (watchers.isEmpty()) {
                            Text(
                                "No one is watching right now.",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            )
                        } else {
                            for (w in watchers) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = (w.viewerHint.ifBlank { "${w.viewerHashPrefix}…" }) + if (w.isOwner) " (Owner)" else " (Shared)",
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp,
                                        )
                                        Text(
                                            text = buildString {
                                                append(w.camLabel)
                                                if (w.channel.isNotBlank()) append(" · ${w.channel}")
                                                append(" · ")
                                                append(if (w.plane == "relay") "VIP fMP4" else "Direct P2P")
                                            },
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                runCatching { api.kickViewer(w.camId, w.peerId) }
                                                    .onSuccess { onMessage("Viewer disconnected"); onRefresh() }
                                                    .onFailure { onMessage("Disconnect failed: ${it.message}") }
                                            }
                                        },
                                        colors = ButtonDefaults.textButtonColors(contentColor = AppleRed),
                                    ) {
                                        Text("Disconnect")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showQrScanner) {
        QrScannerDialog(
            onDismiss = { showQrScanner = false },
            onResult = { raw ->
                showQrScanner = false
                val (kind, code) = WallStateLogic.parseQrCode(raw)
                isShareMode = kind == "share"
                pairCode = code
                showPairDialog = true
            },
        )
    }

    if (showPairDialog) {
        AlertDialog(
            onDismissRequest = { showPairDialog = false },
            title = { Text(if (isShareMode) "Accept Share Invite" else "Pair Camera / NVR") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !isShareMode, onClick = { isShareMode = false }, label = { Text("Pair Device") })
                        FilterChip(selected = isShareMode, onClick = { isShareMode = true }, label = { Text("Accept Share") })
                    }
                    OutlinedTextField(
                        value = pairCode,
                        onValueChange = { pairCode = it.uppercase() },
                        label = { Text("8-Character OTP Code") },
                        singleLine = true,
                    )
                    if (!isShareMode) {
                        OutlinedTextField(
                            value = pairLabel,
                            onValueChange = { pairLabel = it },
                            label = { Text("Optional Label (e.g. Home NVR)") },
                            singleLine = true,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = pairCode.trim().length >= 6,
                    onClick = {
                        scope.launch {
                            runCatching {
                                if (isShareMode) api.acceptShare(pairCode)
                                else api.claimCamera(pairCode, pairLabel)
                            }.onSuccess {
                                showPairDialog = false
                                onMessage(if (isShareMode) "Shared camera added!" else "Device linked!")
                                onRefresh()
                            }.onFailure {
                                onMessage("Failed: ${it.message}")
                            }
                        }
                    },
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { showPairDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun LanRtspScreen(
    profiles: List<LanRtspProfile>,
    onSaveProfiles: (List<LanRtspProfile>) -> Unit,
    onLaunchWall: (List<LanRtspProfile>) -> Unit,
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var subUrl by remember { mutableStateOf("") }
    var mainUrl by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf(RtspTransport.TCP) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("LAN RTSP Wall", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Direct hardware-decoded RTSP (TCP/UDP) · works offline on local Wi-Fi",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
                FilledTonalButton(onClick = { name = ""; subUrl = "rtsp://"; mainUrl = ""; transport = RtspTransport.TCP; showAddDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add")
                }
            }
        }

        if (profiles.isNotEmpty()) {
            item {
                val active = profiles.filter { it.enabledOnWall }.ifEmpty { profiles }
                Button(
                    onClick = { onLaunchWall(active) },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Launch Multi-Camera Wall (${active.size})", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (profiles.isEmpty()) {
            item {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No Local RTSP Streams Saved", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Add local MediaMTX or IP camera RTSP URLs (substream for grid wall + optional HD main stream when focused). Stored locally on this device only.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else {
            items(profiles, key = { it.id }) { p ->
                Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                PillBadge(p.transport.label, AppleBlue)
                            }
                            Text(p.subUrl, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                            if (p.mainUrl.isNotBlank()) {
                                Text("HD: ${p.mainUrl}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = AppleGreen)
                            }
                        }
                        IconButton(onClick = { onLaunchWall(listOf(p)) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Watch")
                        }
                        IconButton(onClick = { onSaveProfiles(profiles.filterNot { it.id == p.id }) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = AppleRed)
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add Local RTSP Stream") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Camera Name") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = subUrl,
                        onValueChange = { subUrl = it },
                        label = { Text("Substream / Primary RTSP URL") },
                        placeholder = { Text("rtsp://192.168.1.x:554/cam1_sub") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = mainUrl,
                        onValueChange = { mainUrl = it },
                        label = { Text("Optional HD Focused RTSP URL") },
                        placeholder = { Text("rtsp://192.168.1.x:554/cam1") },
                        singleLine = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = transport == RtspTransport.TCP, onClick = { transport = RtspTransport.TCP }, label = { Text("RTSP TCP") })
                        FilterChip(selected = transport == RtspTransport.UDP, onClick = { transport = RtspTransport.UDP }, label = { Text("RTSP UDP") })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && subUrl.startsWith("rtsp://"),
                    onClick = {
                        onSaveProfiles(
                            profiles + LanRtspProfile(
                                name = name.trim(),
                                subUrl = subUrl.trim(),
                                mainUrl = mainUrl.trim(),
                                transport = transport,
                            )
                        )
                        showAddDialog = false
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
fun ShareScreen(
    api: FussCamApi,
    ownedCameras: List<CameraItem>,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var selectedCam by remember(ownedCameras) { mutableStateOf(ownedCameras.firstOrNull()) }
    var friendEmail by remember { mutableStateOf("") }
    var allowedChannels by remember { mutableStateOf("") }
    var allowAudio by remember { mutableStateOf(true) }
    var allowVip by remember { mutableStateOf(false) }
    var created by remember { mutableStateOf<ShareCreateResult?>(null) }
    var shares by remember { mutableStateOf<List<ShareItem>>(emptyList()) }

    fun reloadShares() {
        val cam = selectedCam ?: return
        scope.launch {
            runCatching { api.listShares(cam.camId) }.onSuccess { shares = it }
        }
    }

    LaunchedEffect(selectedCam) { reloadShares() }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("Share With Friends", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        if (ownedCameras.isEmpty()) {
            item {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Text("Pair an NVR or camera first to share access.", Modifier.padding(20.dp))
                }
            }
        } else {
            item {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (cam in ownedCameras) {
                                FilterChip(
                                    selected = selectedCam?.camId == cam.camId,
                                    onClick = { selectedCam = cam },
                                    label = { Text(cam.label) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = friendEmail,
                            onValueChange = { friendEmail = it },
                            label = { Text("Friend Email (optional — leave blank for link)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (selectedCam?.isNvr == true) {
                            OutlinedTextField(
                                value = allowedChannels,
                                onValueChange = { allowedChannels = it },
                                label = { Text("Allowed NVR Channels (blank = all, e.g. cam1_sub)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Include Audio")
                            Switch(checked = allowAudio, onCheckedChange = { allowAudio = it })
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Allow My VIP Quota")
                            Switch(checked = allowVip, onCheckedChange = { allowVip = it })
                        }
                        Button(
                            onClick = {
                                val cam = selectedCam ?: return@Button
                                scope.launch {
                                    runCatching {
                                        api.createShare(
                                            camId = cam.camId,
                                            friendEmail = friendEmail.ifBlank { null },
                                            scope = if (allowAudio) "view_audio" else "view",
                                            allowedChannels = allowedChannels.ifBlank { null },
                                            expiresHours = 24,
                                            allowOwnerVip = allowVip,
                                        )
                                    }.onSuccess { res ->
                                        created = res
                                        friendEmail = ""
                                        allowedChannels = ""
                                        reloadShares()
                                        onMessage(if (res.delivered) "Share invite emailed!" else "Invite link created!")
                                    }.onFailure {
                                        onMessage("Share failed: ${it.message}")
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("Create Single-Use Invite") }

                        created?.let { res ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Invite Code: ${res.inviteCode}", fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                    Text(res.inviteUrl, fontSize = 12.sp)
                                    TextButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("Invite", res.inviteUrl))
                                        onMessage("Invite link copied")
                                    }) { Text("Copy Invite Link") }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Text("Active Shares (${shares.size})", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            }
            items(shares, key = { it.shareId }) { s ->
                Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = s.claimedHint.ifBlank { s.recipientHint.ifBlank { s.recipientPrefix } },
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Ch: ${s.allowedChannels} · ${if (s.claimed) "Active" else "Pending"}",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                            )
                        }
                        TextButton(
                            onClick = {
                                val cam = selectedCam ?: return@TextButton
                                scope.launch {
                                    runCatching { api.revokeShare(cam.camId, s.shareId) }
                                        .onSuccess { onMessage("Share revoked"); reloadShares() }
                                }
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = AppleRed),
                        ) { Text("Revoke") }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
fun AccountScreen(
    profile: UserProfile,
    store: SessionStore,
    onSignOut: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Account", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Opaque User Hash", fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        profile.userHash,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("user_hash", profile.userHash))
                        onMessage("User hash copied")
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy")
                    }
                }
                if (profile.emailHint.isNotBlank()) {
                    Text("Masked Hint: ${profile.emailHint}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
                if (profile.isVip) {
                    val usedMin = profile.usedSecToday / 60.0
                    val remMin = (profile.remainingSecToday + 59) / 60
                    val pct = (usedMin / profile.dailyMinutesLimit.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
                    PillBadge("Hand-Picked VIP · ${remMin}m left today", ApplePurple)
                    LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                    Text("${String.format("%.1f", usedMin)} / ${profile.dailyMinutesLimit} min used today", fontSize = 12.sp)
                } else {
                    PillBadge("Standard Direct P2P (STUN)", AppleGreen)
                }
                Text("Server: ${store.serverUrl}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        }
        Button(
            onClick = onSignOut,
            colors = ButtonDefaults.buttonColors(containerColor = AppleRed),
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text("Sign Out", fontWeight = FontWeight.SemiBold, color = Color.White)
        }
    }
}

@Composable
fun PillBadge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.18f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}
