package com.starrim.andriodhajimi.feature.pclink

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * 哨塔卡片统一视觉 Token（与 app 端 HajimiTheme 语义保持一致）。
 *
 * - 圆角规范：顶层主卡 18dp、内嵌子卡 12dp、胶囊/徽章 10dp。
 * - 语义状态色：在线绿 / 暖琥珀警告 / 危急红，深浅主题各自提供高对比度配色，
 *   避免浅底深字在深色模式下刺眼或看不清。
 */
internal object HajimiCardCorners {
    val MainCard = RoundedCornerShape(18.dp)
    val SubCard = RoundedCornerShape(12.dp)
    val Capsule = RoundedCornerShape(10.dp)
}

internal data class HajimiStatusColors(
    val online: Color,
    val onlineContainer: Color,
    val onOnlineContainer: Color,
    val onlineHighlight: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val critical: Color,
)

private val DawnStatusColors = HajimiStatusColors(
    online = Color(0xFF3E7A52),
    onlineContainer = Color(0xFFE1EEE5),
    onOnlineContainer = Color(0xFF1D3A28),
    onlineHighlight = Color(0xFFA9DDB8),
    warning = Color(0xFF9A6A2C),
    warningContainer = Color(0xFFF6E9D6),
    onWarningContainer = Color(0xFF4A3413),
    critical = Color(0xFFA84242),
)

private val DuskStatusColors = HajimiStatusColors(
    online = Color(0xFF8FCB9F),
    onlineContainer = Color(0xFF21352A),
    onOnlineContainer = Color(0xFFD4EBDB),
    onlineHighlight = Color(0xFF6FBF85),
    warning = Color(0xFFD9B173),
    warningContainer = Color(0xFF3A2F1E),
    onWarningContainer = Color(0xFFF0E2C8),
    critical = Color(0xFFD97B7B),
)

@Composable
internal fun hajimiStatusColors(): HajimiStatusColors =
    if (isSystemInDarkTheme()) DuskStatusColors else DawnStatusColors
