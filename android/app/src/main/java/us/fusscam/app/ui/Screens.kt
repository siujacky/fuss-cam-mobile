package us.fusscam.app.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.fusscam.app.BuildConfig
import us.fusscam.app.data.ApiErrors
import us.fusscam.app.R
import us.fusscam.app.data.AnubisPowSolver
import us.fusscam.app.data.ApiException
import us.fusscam.app.data.AuthProtocol
import us.fusscam.app.data.DeviceKeyProtocol
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.LanRtspProfile
import us.fusscam.app.data.LiveWatcher
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecWindow
import us.fusscam.app.data.RtspTransport
import us.fusscam.app.data.SessionStore
import us.fusscam.app.data.SignedInDevice
import us.fusscam.app.data.ShareCreateResult
import us.fusscam.app.data.ShareDuration
import us.fusscam.app.data.ShareItem
import us.fusscam.app.data.ShareScope
import us.fusscam.app.data.UserProfile
import us.fusscam.app.data.WallStateLogic
import java.util.Locale

private const val FORM_TOKEN_MAX_AGE_MS = 12 * 60 * 1000L
private const val MIN_FORM_ELAPSED_MS = 2600L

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
    var formToken by remember { mutableStateOf<String?>(null) }
    var formTokenIssuedAtMs by remember { mutableLongStateOf(0L) }
    var resendCooldownSec by remember { mutableIntStateOf(0) }

    suspend fun ensureFormToken(forceRefresh: Boolean = false): Pair<String, Long> {
        val existing = formToken
        val age = SystemClock.elapsedRealtime() - formTokenIssuedAtMs
        if (!forceRefresh && !existing.isNullOrBlank() && formTokenIssuedAtMs > 0L && age < FORM_TOKEN_MAX_AGE_MS) {
            return existing to formTokenIssuedAtMs
        }
        val fresh = api.fetchFormToken()
        val now = SystemClock.elapsedRealtime()
        formToken = fresh
        formTokenIssuedAtMs = now
        return fresh to now
    }

    fun prefetchFormTokenAsync() {
        scope.launch {
            runCatching { ensureFormToken(forceRefresh = true) }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { ensureFormToken(forceRefresh = true) }
    }

    LaunchedEffect(resendCooldownSec) {
        if (resendCooldownSec > 0) {
            delay(1000L)
            resendCooldownSec = (resendCooldownSec - 1).coerceAtLeast(0)
        }
    }

    fun sendOtpFlow() {
        if (busy) return
        scope.launch {
            busy = true
            errorText = null
            statusText = "Preparing security verification…"
            var tokenConsumed = false
            runCatching {
                val (token, issuedAt) = ensureFormToken(forceRefresh = false)
                val fp = api.getOrCreateDeviceFp()
                statusText = "Checking Anubis Shield gate…"
                val gate = api.emailOtpGate(fp)
                statusText = if (gate.spikeActive) {
                    "High traffic — solving stronger Anubis Shield PoW…"
                } else {
                    "Solving Anubis Shield PoW…"
                }
                val nonce = AnubisPowSolver.solve(gate.challenge, gate.difficulty)
                val elapsed = SystemClock.elapsedRealtime() - issuedAt
                if (elapsed < MIN_FORM_ELAPSED_MS) {
                    statusText = "Finalizing security check…"
                    delay(MIN_FORM_ELAPSED_MS - elapsed)
                }
                val finalElapsed = (SystemClock.elapsedRealtime() - issuedAt).coerceAtLeast(MIN_FORM_ELAPSED_MS)
                statusText = "Sending 6-digit code…"
                // Form token is single-use on the server; clear before submit so it can never be replayed.
                formToken = null
                formTokenIssuedAtMs = 0L
                tokenConsumed = true
                api.startEmailOtp(
                    email = email,
                    powNonce = nonce,
                    powChallenge = gate.challenge,
                    formToken = token,
                    fp = fp,
                    elapsedMs = finalElapsed,
                )
            }.onSuccess { cooldown ->
                step = "otp"
                resendCooldownSec = cooldown.coerceAtLeast(15)
                statusText = "6-digit code sent! Check your email."
            }.onFailure { err ->
                statusText = null
                errorText = AuthProtocol.describe(err, "Failed to send OTP")
                // The code asked for moments ago can still be valid: show the field so it can be entered.
                if (AuthProtocol.isCooldown(err)) step = "otp"
            }
            if (tokenConsumed) {
                prefetchFormTokenAsync()
            }
            busy = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        val p = LocalApplePalette.current
        AppleCard(modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.fusscam_logo),
                    contentDescription = "Fuss-Cam",
                    modifier = Modifier.size(86.dp),
                )
                Text("Sign in to Fuss-Cam", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = p.label)
                Text(
                    "Passwordless Email + 6-digit OTP · Direct P2P WebRTC · Zero-PII",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.secondaryLabel,
                )
                // Shown so the installed build can be identified at a glance when sign-in misbehaves.
                Text(
                    "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.secondaryLabel,
                )

                if (step == "email") {
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it; errorText = null },
                        label = { Text("Email address") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !busy && email.contains("@"),
                        onClick = { sendOtpFlow() },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(50),
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                        else Text("Continue with Email OTP", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    OutlinedTextField(
                        value = otpCode,
                        onValueChange = { otpCode = AuthProtocol.normalizeOtpInput(it); errorText = null },
                        label = { Text("6-Digit Verification Code") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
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
                                    .onFailure {
                                        statusText = null
                                        errorText = AuthProtocol.describe(it, "Verification failed")
                                    }
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(50),
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White)
                        else Text("Verify & Sign In", fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            enabled = !busy && resendCooldownSec == 0,
                            onClick = { sendOtpFlow() },
                        ) {
                            Text(if (resendCooldownSec > 0) "Resend Code (${resendCooldownSec}s)" else "Resend Code")
                        }
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                step = "email"
                                otpCode = ""
                                statusText = null
                                errorText = null
                                resendCooldownSec = 0
                            },
                        ) {
                            Text("Use a different email")
                        }
                    }
                }

                statusText?.let { Text(it, color = p.green, fontSize = 13.sp) }
                errorText?.let { Text(it, color = p.red, fontSize = 13.sp) }

                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onOpenOfflineLanWall,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(50),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Local LAN RTSP Wall (No Sign-In)", fontWeight = FontWeight.Medium)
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
    onUnauthorized: () -> Unit = {},
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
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

    // Auto-refresh watchers every 10s while app is in STARTED foreground state
    val hasOwnedCameras = cameras.any { it.role == "owner" }
    LaunchedEffect(lifecycleOwner, hasOwnedCameras) {
        if (hasOwnedCameras) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(10_000)
                    onRefresh()
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            val p = LocalApplePalette.current
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Cameras & NVR", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = p.label)
                    Text(
                        "Direct P2P WebRTC · zero cloud video relay by default",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.secondaryLabel,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showQrScanner = true }) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = "Scan QR", tint = p.label)
                    }
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = p.label)
                    }
                    FilledTonalButton(
                        onClick = { isShareMode = false; pairCode = ""; showPairDialog = true },
                        shape = RoundedCornerShape(50),
                    ) {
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
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(50),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open All ${cameras.size} Cameras on Multi-Tile Wall", fontWeight = FontWeight.SemiBold)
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
                val p = LocalApplePalette.current
                AppleCard {
                    Text("No Cameras Linked Yet", fontWeight = FontWeight.SemiBold, color = p.label)
                    Text(
                        "Tap Pair or Scan QR to link your OpenWrt CCTV-NVR or standalone camera with an 8-character OTP.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.secondaryLabel,
                    )
                }
            }
        } else {
            items(cameras, key = { it.camId }) { cam ->
                val p = LocalApplePalette.current
                AppleCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = cam.label,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 17.sp,
                                    color = p.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (cam.isNvr) {
                                    PillBadge("NVR", p.accent)
                                }
                                if (!cam.isOwner && cam.canPtz) {
                                    PillBadge("PTZ", p.accent)
                                }
                            }
                            if (cam.supportsRecordingsDevice) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (cam.canAccessRecordings) {
                                        PillBadge("Rec: ${cam.recWindow.shortLabel}", p.purple)
                                    } else {
                                        PillBadge("Live only", Color(0xFF8E8E93))
                                    }
                                }
                            }
                            Text(
                                "${if (cam.isOwner) "Owned" else "Shared · ${ShareScope.displayLabel(cam.scope)} (${cam.allowedChannels})"} · ${cam.camId.take(10)}",
                                fontSize = 12.sp,
                                color = p.secondaryLabel,
                            )
                        }
                        PillBadge(
                            text = if (cam.online) "Live" else "Standby",
                            color = if (cam.online) p.green else Color(0xFF8E8E93),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { onWatchCamera(cam) },
                            shape = RoundedCornerShape(50),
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
                                            .onFailure { err ->
                                                if (err is ApiException && err.statusCode == 401) onUnauthorized()
                                                else onMessage(ApiErrors.describe(err, "Unlink failed"))
                                            }
                                    }
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = p.red),
                            ) {
                                Text("Unlink")
                            }
                        }
                    }
                }
            }
        }

        // Live Viewers ("Who's Watching What")
        if (cameras.any { it.role == "owner" }) {
            item {
                val p = LocalApplePalette.current
                AppleCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Live Viewers", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = p.label)
                        PillBadge("${watchers.size} watching", if (watchers.isNotEmpty()) p.green else Color(0xFF8E8E93))
                    }
                    if (watchers.isEmpty()) {
                        Text(
                            "No one is watching right now.",
                            fontSize = 13.sp,
                            color = p.secondaryLabel,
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
                                        color = p.label,
                                    )
                                    Text(
                                        text = buildString {
                                            append(w.camLabel)
                                            if (w.channel.isNotBlank()) append(" · ${w.channel}")
                                            append(" · ")
                                            append(if (w.plane == "relay") "VIP fMP4" else "Direct P2P")
                                        },
                                        fontSize = 12.sp,
                                        color = p.secondaryLabel,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            runCatching { api.kickViewer(w.camId, w.peerId) }
                                                .onSuccess { onMessage("Viewer disconnected"); onRefresh() }
                                                .onFailure { err ->
                                                    if (err is ApiException && err.statusCode == 401) onUnauthorized()
                                                    else onMessage(ApiErrors.describe(err, "Disconnect failed"))
                                                }
                                        }
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = p.red),
                                ) {
                                    Text("Disconnect")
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
                if (code.isBlank()) {
                    onMessage("Unsupported or invalid Fuss-Cam QR code")
                } else {
                    isShareMode = kind == "share"
                    pairCode = code
                    showPairDialog = true
                }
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
                            }.onFailure { err ->
                                if (err is ApiException && err.statusCode == 401) {
                                    showPairDialog = false
                                    onUnauthorized()
                                } else {
                                    onMessage(ApiErrors.describe(err, "Could not add the camera"))
                                }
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
    onBackToSignIn: (() -> Unit)? = null,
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
            val p = LocalApplePalette.current
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("LAN RTSP Wall", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = p.label)
                    Text(
                        "Direct hardware-decoded RTSP (TCP/UDP) · works offline on local Wi-Fi",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.secondaryLabel,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (onBackToSignIn != null) {
                        OutlinedButton(onClick = onBackToSignIn, shape = RoundedCornerShape(50)) {
                            Text("Sign In")
                        }
                    }
                    FilledTonalButton(
                        onClick = { name = ""; subUrl = "rtsp://"; mainUrl = ""; transport = RtspTransport.TCP; showAddDialog = true },
                        shape = RoundedCornerShape(50),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add")
                    }
                }
            }
        }

        if (profiles.isNotEmpty()) {
            item {
                val active = profiles.filter { it.enabledOnWall }.ifEmpty { profiles }
                Button(
                    onClick = { onLaunchWall(active) },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(50),
                ) {
                    Icon(Icons.Default.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Launch Multi-Camera Wall (${active.size})", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (profiles.isEmpty()) {
            item {
                val p = LocalApplePalette.current
                AppleCard {
                    Text("No Local RTSP Streams Saved", fontWeight = FontWeight.SemiBold, color = p.label)
                    Text(
                        "Add local MediaMTX or IP camera RTSP URLs (substream for grid wall + optional HD main stream when focused). Stored locally on this device only.",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.secondaryLabel,
                    )
                }
            }
        } else {
            items(profiles, key = { it.id }) { prof ->
                val pal = LocalApplePalette.current
                AppleCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(prof.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = pal.label)
                                PillBadge(prof.transport.label, pal.accent)
                            }
                            Text(
                                WallStateLogic.maskRtspPassword(prof.subUrl),
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = pal.secondaryLabel,
                            )
                            if (prof.mainUrl.isNotBlank()) {
                                Text(
                                    "HD: ${WallStateLogic.maskRtspPassword(prof.mainUrl)}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = pal.green,
                                )
                            }
                        }
                        IconButton(onClick = { onLaunchWall(listOf(prof)) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Watch", tint = pal.accent)
                        }
                        IconButton(onClick = { onSaveProfiles(profiles.filterNot { it.id == prof.id }) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = pal.red)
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
                val subValid = WallStateLogic.isValidRtspUrl(subUrl)
                val mainValid = WallStateLogic.isValidRtspUrl(mainUrl, allowEmpty = true)
                Button(
                    enabled = name.isNotBlank() && subValid && mainValid,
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
    onUnauthorized: () -> Unit = {},
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var selectedCam by remember(ownedCameras) { mutableStateOf(ownedCameras.firstOrNull()) }
    var friendEmail by remember { mutableStateOf("") }
    var allowedChannels by remember { mutableStateOf("") }
    var selectedScope by remember { mutableStateOf(ShareScope.VIEW_AUDIO) }
    var selectedDuration by remember { mutableStateOf(ShareDuration.FOREVER) }
    var selectedRecWindow by remember { mutableStateOf(RecWindow.NONE) }
    var allowVip by remember { mutableStateOf(false) }
    var created by remember { mutableStateOf<ShareCreateResult?>(null) }
    var shares by remember { mutableStateOf<List<ShareItem>>(emptyList()) }

    fun reloadShares() {
        val cam = selectedCam ?: return
        scope.launch {
            runCatching { api.listShares(cam.camId) }
                .onSuccess { shares = it }
                .onFailure { err ->
                    if (err is ApiException && err.statusCode == 401) onUnauthorized()
                }
        }
    }

    LaunchedEffect(selectedCam) {
        if (selectedCam?.supportsRecordingsDevice != true) {
            selectedRecWindow = RecWindow.NONE
        }
        reloadShares()
    }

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
                val p = LocalApplePalette.current
                AppleCard {
                    Text("Pair an NVR or camera first to share access.", color = p.secondaryLabel)
                }
            }
        } else {
            item {
                val p = LocalApplePalette.current
                AppleCard {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ownedCameras, key = { it.camId }) { cam ->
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
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (selectedCam?.isNvr == true) {
                        OutlinedTextField(
                            value = allowedChannels,
                            onValueChange = { allowedChannels = it },
                            label = { Text("Allowed NVR Channels (blank = all, e.g. cam1)") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Access Scope", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.secondaryLabel)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedScope == ShareScope.VIEW,
                                onClick = { selectedScope = ShareScope.VIEW },
                                label = { Text(ShareScope.VIEW.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                            FilterChip(
                                selected = selectedScope == ShareScope.VIEW_AUDIO,
                                onClick = { selectedScope = ShareScope.VIEW_AUDIO },
                                label = { Text(ShareScope.VIEW_AUDIO.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedScope == ShareScope.VIEW_PTZ,
                                onClick = { selectedScope = ShareScope.VIEW_PTZ },
                                label = { Text(ShareScope.VIEW_PTZ.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                            FilterChip(
                                selected = selectedScope == ShareScope.VIEW_AUDIO_PTZ,
                                onClick = { selectedScope = ShareScope.VIEW_AUDIO_PTZ },
                                label = { Text(ShareScope.VIEW_AUDIO_PTZ.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    // Access Duration selector
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Access Duration", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.secondaryLabel)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedDuration == ShareDuration.FOREVER,
                                onClick = { selectedDuration = ShareDuration.FOREVER },
                                label = { Text(ShareDuration.FOREVER.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                            FilterChip(
                                selected = selectedDuration == ShareDuration.HOURS_24,
                                onClick = { selectedDuration = ShareDuration.HOURS_24 },
                                label = { Text(ShareDuration.HOURS_24.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedDuration == ShareDuration.DAYS_7,
                                onClick = { selectedDuration = ShareDuration.DAYS_7 },
                                label = { Text(ShareDuration.DAYS_7.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                            FilterChip(
                                selected = selectedDuration == ShareDuration.DAYS_30,
                                onClick = { selectedDuration = ShareDuration.DAYS_30 },
                                label = { Text(ShareDuration.DAYS_30.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    // Recording History Access selector (for NVR / rec-capable devices)
                    if (selectedCam?.supportsRecordingsDevice == true) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Recording History Access", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.secondaryLabel)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = selectedRecWindow == RecWindow.NONE,
                                    onClick = { selectedRecWindow = RecWindow.NONE },
                                    label = { Text(RecWindow.NONE.shortLabel, maxLines = 1) },
                                    modifier = Modifier.weight(1f),
                                )
                                FilterChip(
                                    selected = selectedRecWindow == RecWindow.HOURS_24,
                                    onClick = { selectedRecWindow = RecWindow.HOURS_24 },
                                    label = { Text(RecWindow.HOURS_24.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.weight(1f),
                                )
                                FilterChip(
                                    selected = selectedRecWindow == RecWindow.DAYS_7,
                                    onClick = { selectedRecWindow = RecWindow.DAYS_7 },
                                    label = { Text(RecWindow.DAYS_7.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = selectedRecWindow == RecWindow.DAYS_30,
                                    onClick = { selectedRecWindow = RecWindow.DAYS_30 },
                                    label = { Text(RecWindow.DAYS_30.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.weight(1f),
                                )
                                FilterChip(
                                    selected = selectedRecWindow == RecWindow.ALL,
                                    onClick = { selectedRecWindow = RecWindow.ALL },
                                    label = { Text(RecWindow.ALL.shortLabel, maxLines = 1) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = "Selected: ${selectedRecWindow.label}",
                                fontSize = 11.sp,
                                color = p.secondaryLabel,
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Allow My VIP Quota", color = p.label)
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
                                        scope = selectedScope.wireValue,
                                        allowedChannels = allowedChannels.ifBlank { null },
                                        expiresHours = selectedDuration.expiresInHours,
                                        allowOwnerVip = allowVip,
                                        recWindow = if (cam.supportsRecordingsDevice) selectedRecWindow else RecWindow.NONE,
                                    )
                                }.onSuccess { res ->
                                    created = res
                                    friendEmail = ""
                                    allowedChannels = ""
                                    reloadShares()
                                    onMessage(if (res.delivered) "Share invite emailed!" else "Invite link created!")
                                }.onFailure { err ->
                                    if (err is ApiException && err.statusCode == 401) onUnauthorized()
                                    else onMessage(ApiErrors.describe(err, "Share failed"))
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(50),
                    ) { Text("Create Single-Use Invite", fontWeight = FontWeight.SemiBold) }

                    created?.let { res ->
                        Card(
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = p.segTrack),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Invite Code: ${res.inviteCode}", fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = p.label)
                                Text(res.inviteUrl, fontSize = 12.sp, color = p.secondaryLabel)
                                TextButton(onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val clip = ClipData.newPlainText("Invite", res.inviteUrl)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        clip.description.extras = PersistableBundle().apply {
                                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                        }
                                    }
                                    cm.setPrimaryClip(clip)
                                    onMessage("Invite link copied")
                                }) { Text("Copy Invite Link") }
                            }
                        }
                    }
                }
            }

            item {
                Text("Active Shares (${shares.size})", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = LocalApplePalette.current.label)
            }
            items(shares, key = { it.shareId }) { s ->
                val p = LocalApplePalette.current
                AppleCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = s.claimedHint.ifBlank { s.recipientHint.ifBlank { s.recipientPrefix } },
                                fontWeight = FontWeight.SemiBold,
                                color = p.label,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PillBadge(
                                    text = ShareScope.displayLabel(s.scope),
                                    color = if (ShareScope.allowsPtz(s.scope)) p.accent else Color(0xFF8E8E93),
                                )
                                if (s.allowRecordings && s.recWindow != RecWindow.NONE) {
                                    PillBadge(
                                        text = "Rec: ${s.recWindow.shortLabel}",
                                        color = p.purple,
                                    )
                                } else {
                                    PillBadge(
                                        text = "Live only",
                                        color = Color(0xFF8E8E93),
                                    )
                                }
                            }
                            Text(
                                text = "Ch: ${s.allowedChannels} · ${if (s.claimed) "Active" else "Pending"} · ${RecProtocol.formatExpirySummary(s.expiresAtMs)}",
                                fontSize = 12.sp,
                                color = p.secondaryLabel,
                            )
                        }
                        TextButton(
                            onClick = {
                                val cam = selectedCam ?: return@TextButton
                                scope.launch {
                                    runCatching { api.revokeShare(cam.camId, s.shareId) }
                                        .onSuccess { onMessage("Share revoked"); reloadShares() }
                                        .onFailure { err ->
                                            if (err is ApiException && err.statusCode == 401) onUnauthorized()
                                            else onMessage(ApiErrors.describe(err, "Revoke failed"))
                                        }
                                }
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = p.red),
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
    api: FussCamApi,
    onSignOut: () -> Unit,
    onSignedOutEverywhere: (String) -> Unit,
    onUnauthorized: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val p = LocalApplePalette.current
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<SignedInDevice>>(emptyList()) }
    var showSignOutAll by remember { mutableStateOf(false) }
    var removePasskeys by remember { mutableStateOf(false) }
    var signingOutAll by remember { mutableStateOf(false) }

    fun loadDevices() {
        scope.launch {
            runCatching { api.listDevices() }
                .onSuccess { devices = it }
                .onFailure { err -> if (err is ApiException && err.statusCode == 401) onUnauthorized() }
        }
    }
    LaunchedEffect(Unit) { loadDevices() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Account", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = p.label)
        AppleCard {
            Text("Opaque User Hash", fontWeight = FontWeight.SemiBold, color = p.label)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    profile.userHash,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = p.secondaryLabel,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("user_hash", profile.userHash))
                    onMessage("User hash copied")
                }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy", tint = p.accent)
                }
            }
            if (profile.emailHint.isNotBlank()) {
                Text("Masked Hint: ${profile.emailHint}", fontSize = 13.sp, color = p.secondaryLabel)
            }
            if (profile.isVip) {
                val usedMin = profile.usedSecToday / 60.0
                val remMin = (profile.remainingSecToday + 59) / 60
                val pct = (usedMin / profile.dailyMinutesLimit.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
                PillBadge("Hand-Picked VIP · ${remMin}m left today", p.purple)
                LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                Text("${String.format(Locale.US, "%.1f", usedMin)} / ${profile.dailyMinutesLimit} min used today", fontSize = 12.sp, color = p.secondaryLabel)
            } else {
                PillBadge("Standard Direct P2P (STUN)", p.green)
            }
            Text("Server: ${store.serverUrl}", fontSize = 12.sp, color = p.secondaryLabel)
            Text(
                DeviceKeyProtocol.signedInCaption(store.deviceKeyExpiresAtMs, store.deviceKeyNote),
                fontSize = 12.sp,
                color = p.secondaryLabel,
            )
        }
        AppleCard {
            Text("Signed-in devices", fontWeight = FontWeight.SemiBold, color = p.label)
            if (devices.isEmpty()) {
                Text(
                    "Devices that stay signed in for 30 days appear here.",
                    fontSize = 13.sp,
                    color = p.secondaryLabel,
                )
            }
            for (device in devices) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        DeviceKeyProtocol.deviceLine(device),
                        fontSize = 13.sp,
                        color = p.label,
                        modifier = Modifier.weight(1f),
                    )
                    if (!device.current) {
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { api.signOutDevice(device.id) }
                                    .onSuccess {
                                        onMessage("Device signed out")
                                        loadDevices()
                                    }
                                    .onFailure { err ->
                                        if (err is ApiException && err.statusCode == 401) {
                                            onUnauthorized()
                                        } else {
                                            onMessage(AuthProtocol.describe(err, "Could not sign that device out"))
                                        }
                                    }
                            }
                        }) {
                            Text("Sign out", color = p.red)
                        }
                    }
                }
            }
        }
        Button(
            onClick = onSignOut,
            colors = ButtonDefaults.buttonColors(containerColor = p.red),
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(50),
        ) {
            Text("Sign Out", fontWeight = FontWeight.SemiBold, color = Color.White)
        }
        OutlinedButton(
            onClick = {
                removePasskeys = false
                showSignOutAll = true
            },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(50),
        ) {
            Text("Sign Out All Devices", fontWeight = FontWeight.SemiBold, color = p.red)
        }
    }

    if (showSignOutAll) {
        AlertDialog(
            onDismissRequest = { if (!signingOutAll) showSignOutAll = false },
            title = { Text("Sign out all devices?") },
            text = {
                Column {
                    Text("Every phone, tablet and browser signed in to this account will have to sign in again.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = removePasskeys, onCheckedChange = { removePasskeys = it })
                        Text("Also remove all passkeys")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !signingOutAll,
                    onClick = {
                        signingOutAll = true
                        scope.launch {
                            runCatching { api.signOutEverywhere(removePasskeys) }
                                .onSuccess { result ->
                                    showSignOutAll = false
                                    onSignedOutEverywhere(
                                        DeviceKeyProtocol.signedOutEverywhereMessage(result.passkeysLeft, result.passkeysRemoved)
                                    )
                                }
                                .onFailure { err ->
                                    // Nothing was signed out: say so, and leave this device as it is.
                                    signingOutAll = false
                                    showSignOutAll = false
                                    if (err is ApiException && err.statusCode == 401) {
                                        onUnauthorized()
                                    } else {
                                        onMessage(AuthProtocol.describe(err, "Could not sign out other devices"))
                                    }
                                }
                        }
                    },
                ) {
                    Text("Sign Out All", color = p.red)
                }
            },
            dismissButton = {
                TextButton(enabled = !signingOutAll, onClick = { showSignOutAll = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * Shown when a session is saved but the profile has not loaded. The person is still signed in; the server
 * has simply not answered yet. While that lasts the screen keeps trying, because a tablet on a wall has
 * nobody to tap Retry.
 */
@Composable
fun SessionRestoreScreen(
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onOpenOfflineLanWall: () -> Unit,
    onSignOut: () -> Unit,
) {
    val p = LocalApplePalette.current
    // This screen never just sits there. If nothing is being loaded when it appears, it starts the load itself:
    // at app start, and whenever a session was saved without anybody loading the profile afterwards.
    LaunchedEffect(Unit) {
        if (!loading && error == null) onRetry()
    }
    LaunchedEffect(error != null) {
        if (error != null) {
            while (true) {
                delay(15_000)
                onRetry()
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (error == null) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text("Connecting to Fuss-Cam\u2026", color = p.secondaryLabel)
        } else {
            Text(
                "Can't reach Fuss-Cam",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = p.label,
            )
            Spacer(Modifier.height(8.dp))
            Text("You're still signed in on this device.", color = p.label)
            Spacer(Modifier.height(4.dp))
            Text(error, fontSize = 13.sp, color = p.secondaryLabel)
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onRetry,
                enabled = !loading,
                colors = ButtonDefaults.buttonColors(containerColor = p.accent),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(50),
            ) {
                Text(if (loading) "Trying\u2026" else "Retry", fontWeight = FontWeight.SemiBold, color = Color.White)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onOpenOfflineLanWall,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(50),
            ) {
                Text("Local LAN RTSP Wall", fontWeight = FontWeight.Medium)
            }
            TextButton(onClick = onSignOut) {
                Text("Sign Out", color = p.red)
            }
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
