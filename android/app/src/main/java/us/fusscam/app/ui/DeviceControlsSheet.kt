package us.fusscam.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import us.fusscam.app.data.UdcpCamEvent
import us.fusscam.app.data.UdcpDeviceCaps
import us.fusscam.app.data.UdcpDeviceState
import us.fusscam.app.data.UdcpProtocol

private data class UdcpActionChip(
    val label: String,
    val primary: Boolean = false,
    val danger: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Dynamic UDCP v1 device controls & telemetry strip.
 * Automatically renders only controls supported by [caps] and permitted for [canControl] / [isOwner].
 */
@Composable
fun DeviceControlsBar(
    caps: UdcpDeviceCaps?,
    state: UdcpDeviceState?,
    liveEvents: List<UdcpCamEvent>,
    canControl: Boolean,
    isOwner: Boolean,
    notice: String?,
    noticeIsError: Boolean,
    onSendControl: (String, Map<String, Any>) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (caps == null && liveEvents.isEmpty()) return

    val c = caps?.controls
    val chips = mutableListOf<UdcpActionChip>()
    if (c != null) {
        if (canControl && c.chime) {
            chips += UdcpActionChip("Ring Chime", primary = true) { onSendControl("chime", emptyMap()) }
        }
        if (canControl && c.floodlight) {
            val nextOn = !(state?.floodlight ?: false)
            chips += UdcpActionChip(if (nextOn) "Floodlight ON" else "Floodlight OFF", primary = nextOn) {
                onSendControl("floodlight", mapOf("on" to nextOn))
            }
        }
        if (canControl && c.siren) {
            val nextS = !(state?.siren ?: false)
            chips += UdcpActionChip(if (nextS) "Siren 10s" else "Stop Siren", danger = nextS) {
                onSendControl("siren", mapOf("on" to nextS, "duration_sec" to 10))
            }
        }
        if (canControl && c.irMode.isNotEmpty()) {
            c.irMode.forEach { m ->
                chips += UdcpActionChip("IR ${m.uppercase()}", primary = state?.irMode == m) {
                    onSendControl("ir_mode", mapOf("mode" to m))
                }
            }
        }
        if (canControl && c.aiDetect) {
            val nextAi = !(state?.aiDetect ?: true)
            chips += UdcpActionChip(if (nextAi) "Enable AI" else "Pause AI") {
                onSendControl("ai_detect", mapOf("enabled" to nextAi))
            }
        }
        if (isOwner && c.speakIp) {
            chips += UdcpActionChip("Speak IP") { onSendControl("speak_ip", mapOf("action" to "now")) }
        }
        if (isOwner && c.bleSetup) {
            chips += UdcpActionChip("BLE Setup") { onSendControl("ble_setup", mapOf("on" to true)) }
        }
        if (isOwner && c.reboot) {
            chips += UdcpActionChip("Reboot", danger = true) { onSendControl("reboot", emptyMap()) }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = Color(0xE614161D),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.5.dp, Color(0x28FFFFFF)),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (caps != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${UdcpProtocol.deviceClassLabel(caps.deviceClass)} · ${caps.model.ifBlank { caps.platform }}",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    state?.batteryPct?.let { pct ->
                        Text(
                            text = "Bat $pct%${if (state.charging == true) " ⚡" else ""}",
                            color = if (pct <= 20) Color(0xFFFFD60A) else Color(0xFF34C759),
                            fontSize = 12.sp,
                        )
                    }
                    state?.lteRssi?.let { rssi ->
                        Text(text = "4G $rssi dBm", color = Color(0xFF64D2FF), fontSize = 12.sp)
                    } ?: state?.wifiRssi?.let { rssi ->
                        Text(text = "Wi-Fi $rssi dBm", color = Color(0xFFA2A7B5), fontSize = 12.sp)
                    }
                }
            }

            if (chips.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(chips) { chip ->
                        val bg = when {
                            chip.danger -> Color(0xFFFF453A)
                            chip.primary -> Color(0xFF0A84FF)
                            else -> Color(0xFF2C2F3A)
                        }
                        Button(
                            onClick = chip.onClick,
                            colors = ButtonDefaults.buttonColors(containerColor = bg, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(text = chip.label, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }

            notice?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = msg,
                    color = if (noticeIsError) Color(0xFFFF6961) else Color(0xFF34C759),
                    fontSize = 11.sp,
                )
            }

            liveEvents.firstOrNull()?.let { ev ->
                Text(
                    text = "Event: ${ev.event.uppercase()}${if (ev.detail.isNotBlank()) " — ${ev.detail}" else ""}",
                    color = Color(0xFFFFD60A),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
