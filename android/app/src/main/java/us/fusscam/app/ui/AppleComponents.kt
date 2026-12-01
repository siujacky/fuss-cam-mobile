package us.fusscam.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import us.fusscam.app.R

/**
 * Apple HIG rounded elevated surface card with crisp 0.5dp border hairline.
 */
@Composable
fun AppleCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalApplePalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = p.card,
        border = BorderStroke(0.5.dp, p.cardBorder),
        shadowElevation = if (p.isDark) 0.dp else 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/**
 * Apple HIG frosted top navigation bar matching https://fuss-cam.us/ header.
 */
@Composable
fun AppleTopBar(
    badgeText: String,
    badgeColor: Color,
    isDark: Boolean,
    onToggleTheme: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    val p = LocalApplePalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(p.frostedBar)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = painterResource(id = R.drawable.fusscam_logo),
                contentDescription = "Fuss-Cam",
                modifier = Modifier.size(30.dp),
            )
            Spacer(Modifier.width(9.dp))
            Text(
                text = "Fuss-Cam",
                color = p.label,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                letterSpacing = (-0.4).sp,
            )
            Spacer(Modifier.width(8.dp))
            PillBadge(text = badgeText, color = badgeColor)
            Spacer(Modifier.weight(1f))
            trailing()
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(p.segTrack)
                    .clickable(onClick = onToggleTheme),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isDark) Icons.Default.LightMode else Icons.Default.DarkMode,
                    contentDescription = "Toggle Appearance",
                    tint = p.label,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = p.hairline.copy(alpha = 0.6f))
    }
}

/**
 * Apple iOS/macOS style segmented control pill bar.
 */
@Composable
fun AppleSegmentedBar(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalApplePalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(p.segTrack)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items.forEachIndexed { idx, label ->
            val active = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (active) p.segActive else Color.Transparent)
                    .then(
                        if (active && !p.isDark) Modifier.border(0.5.dp, Color(0x18000000), RoundedCornerShape(11.dp))
                        else Modifier
                    )
                    .clickable { onSelect(idx) }
                    .padding(vertical = 8.dp, horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (active) p.label else p.secondaryLabel,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Apple glassmorphic dark overlay button for full-screen video controls.
 */
@Composable
fun AppleGlassPillButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(38.dp),
        shape = RoundedCornerShape(50),
        color = Color(0xB81C1C1E),
        border = BorderStroke(0.5.dp, Color(0x38FFFFFF)),
        contentColor = tint,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            content()
        }
    }
}
