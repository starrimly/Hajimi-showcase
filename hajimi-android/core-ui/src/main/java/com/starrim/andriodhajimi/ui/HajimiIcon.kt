package com.starrim.andriodhajimi.ui

import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector

data class SymbolColors(
    val shieldBlue: Color,
    val rumiGreen: Color,
    val hubPurple: Color,
    val alertApricot: Color,
)

private val DawnNavColors = SymbolColors(
    shieldBlue = Color(0xFF3B6EA5),
    rumiGreen = Color(0xFF387251),
    hubPurple = Color(0xFF6D5A93),
    alertApricot = Color(0xFF96632C),
)

private val DuskNavColors = SymbolColors(
    shieldBlue = Color(0xFF9BBCE4),
    rumiGreen = Color(0xFF96C4A6),
    hubPurple = Color(0xFFB4A3D6),
    alertApricot = Color(0xFFD9AE79),
)

@Composable
fun hajimiNavColors(): SymbolColors =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.45f) DuskNavColors else DawnNavColors

/** Respect disabled controls, filled buttons and explicit status tints. */
@Composable
private fun symbolColor(vector: ImageVector): Color {
    val base = LocalContentColor.current
    val scheme = MaterialTheme.colorScheme
    if (base.alpha < 1f || (base != scheme.onSurface && base != scheme.onSurfaceVariant &&
            base != scheme.primary && base != scheme.secondary)) return base
    val colors = hajimiNavColors()
    return when (vector.name.substringAfterLast('.')) {
        "DeleteOutline", "StopCircle", "LinkOff" -> scheme.error
        "Spa", "MenuBook", "Check", "CheckCircle", "DoneAll", "TaskAlt", "BatterySaver",
        "DirectionsRun", "Edit", "EditNote", "CloudDone", "Place", "MyLocation" -> colors.rumiGreen
        "Campaign", "Alarm", "NotificationsActive", "WarningAmber", "ContentPaste",
        "Mic", "FileUpload" -> colors.alertApricot
        "Hub", "BarChart", "ShowChart", "Speed", "NightsStay", "SportsEsports", "Tune",
        "SettingsApplications", "Settings", "Search" -> colors.hubPurple
        "Shield", "Computer", "Lock", "LockOpen", "CloudSync", "Refresh", "Usb", "Dns",
        "QrCodeScanner", "Radar", "Sync", "Dialpad", "OpenInNew", "Send" -> colors.shieldBlue
        else -> base
    }
}

@Composable
fun HajimiIcon(
    imageVector: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = symbolColor(imageVector),
) {
    Icon(imageVector, contentDescription, modifier, tint)
}
