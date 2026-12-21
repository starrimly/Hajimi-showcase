package com.starrim.andriodhajimi.feature.rumi

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Dawn-Dusk Paper + Abstract Shimmer welcome header for starrim.
 * - Replaces heavy multi-stop saturation gradients with warm paper / dusk charcoal tints and 1dp outline.
 * - Renders minimalist vector cues with an ultra-slow 7-second breathing shimmer (zero visual clutter,
 *   ultra-low battery cost, never competes with today's tasks below).
 */
@Composable
internal fun RumiWelcomeHeader(
    weather: WeatherSnapshot?,
    isNotionConfigured: Boolean,
    pendingSyncCount: Int,
    isSyncing: Boolean,
    onTapSync: () -> Unit,
    onTapWeatherCity: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isSystemInDarkTheme()
    val nowTime = LocalTime.now()
    val today = LocalDate.now()
    val scene = RumiNotionConstants.resolveWelcomeScene(nowTime.hour, weather?.weatherCode)
    val greeting = RumiNotionConstants.greetingForHour(nowTime.hour)
    val weekStr = when (today.dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }
    val dateLine = "${today.monthValue} 月 ${today.dayOfMonth} 日 $weekStr"
    val weatherLine = buildString {
        append(scene.label)
        if (weather != null && weather.temperatureC != null) {
            append("  ${weather.temperatureC.roundToInt()}°C")
            if (weather.conditionLabel.isNotBlank() && weather.conditionLabel != scene.label) {
                append(" / ${weather.conditionLabel}")
            }
            if (weather.cityName.isNotBlank()) {
                append(" / ${weather.cityName}")
            }
        } else {
            append("  本地时段")
        }
    }

    // Ultra-slow 7s linear phase for subtle abstract shimmer (auto-stopped when off-screen)
    val transition = rememberInfiniteTransition(label = "abstract_shimmer")
    val shimmerPhase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 7000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmer_phase",
    )

    Crossfade(
        targetState = scene,
        animationSpec = tween(durationMillis = 480),
        label = "welcome_scene_fade",
        modifier = modifier,
    ) { activeScene ->
        val palette = abstractPaperPalette(activeScene, isDark)
        Surface(
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)),
            color = palette.baseBg,
            modifier = Modifier
                .fillMaxWidth()
                .height(128.dp)
                .clip(RoundedCornerShape(22.dp)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(palette.baseBg, palette.softTint),
                        ),
                    ),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawAbstractShimmerScene(
                        scene = activeScene,
                        glow = palette.shimmerColor,
                        phase = shimmerPhase,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = dateLine,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.subText,
                        )

                        Surface(
                            shape = CircleShape,
                            color = palette.pillBg,
                            border = BorderStroke(1.dp, palette.pillBorder),
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(enabled = !isSyncing, onClick = onTapSync),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (isSyncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.6.dp,
                                        color = palette.mainText,
                                    )
                                } else {
                                    HajimiIcon(
                                        imageVector = when {
                                            !isNotionConfigured -> Icons.Rounded.CloudOff
                                            pendingSyncCount > 0 -> Icons.Rounded.Sync
                                            else -> Icons.Rounded.CloudDone
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                        tint = palette.subText,
                                    )
                                }
                                Text(
                                    text = when {
                                        isSyncing -> "同步中"
                                        !isNotionConfigured -> "仅本地"
                                        pendingSyncCount > 0 -> "待同步 $pendingSyncCount"
                                        else -> "Notion 已同步"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.mainText,
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = greeting,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Medium,
                            color = palette.mainText,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onTapWeatherCity),
                        ) {
                            HajimiIcon(
                                imageVector = Icons.Rounded.Place,
                                contentDescription = "切换天气城市",
                                modifier = Modifier.size(13.dp),
                                tint = palette.subText,
                            )
                            Text(
                                text = weatherLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.subText,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class AbstractPaperPalette(
    val baseBg: Color,
    val softTint: Color,
    val shimmerColor: Color,
    val mainText: Color,
    val subText: Color,
    val pillBg: Color,
    val pillBorder: Color,
)

private fun abstractPaperPalette(scene: WelcomeScene, isDark: Boolean): AbstractPaperPalette {
    val forceNightSurface = scene == WelcomeScene.STARRY_NIGHT
    if (isDark || forceNightSurface) {
        val shimmer = when (scene) {
            WelcomeScene.MORNING_SUN -> Color(0xFFE5B88E)
            WelcomeScene.BRIGHT_SUN -> Color(0xFFDFCFA6)
            WelcomeScene.RAIN -> Color(0xFF9CB5C9)
            WelcomeScene.SNOW -> Color(0xFFD9E2EC)
            WelcomeScene.SUNSET_GLOW, WelcomeScene.SUNSET -> Color(0xFFD99A89)
            WelcomeScene.STARRY_NIGHT -> Color(0xFFC9D6EB)
        }
        val base = if (forceNightSurface) Color(0xFF171B22) else Color(0xFF1C1F24)
        val tint = if (forceNightSurface) Color(0xFF1E2531) else Color(0xFF23272E)
        return AbstractPaperPalette(
            baseBg = base,
            softTint = tint,
            shimmerColor = shimmer,
            mainText = Color(0xFFE6E4DF),
            subText = Color(0xFFA2A19B),
            pillBg = Color(0xFF252A33),
            pillBorder = Color(0xFF333944),
        )
    }

    // Dawn warm rice-paper surfaces with whisper-soft tint on the right horizon
    val (tint, shimmer) = when (scene) {
        WelcomeScene.MORNING_SUN -> Color(0xFFFBF2E8) to Color(0xFFD99E73)
        WelcomeScene.BRIGHT_SUN -> Color(0xFFF7F4EC) to Color(0xFFCBB17D)
        WelcomeScene.RAIN -> Color(0xFFF0F3F5) to Color(0xFF7D97AB)
        WelcomeScene.SNOW -> Color(0xFFF4F6F8) to Color(0xFF9FB2C2)
        WelcomeScene.SUNSET_GLOW, WelcomeScene.SUNSET -> Color(0xFFF9EFEA) to Color(0xFFC98778)
        WelcomeScene.STARRY_NIGHT -> Color(0xFF171B22) to Color(0xFFC9D6EB)
    }
    return AbstractPaperPalette(
        baseBg = Color(0xFFFFFFFF),
        softTint = tint,
        shimmerColor = shimmer,
        mainText = Color(0xFF2C2C2A),
        subText = Color(0xFF6B6963),
        pillBg = Color(0xFFF7F5F0),
        pillBorder = Color(0xFFE4E0D8),
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAbstractShimmerScene(
    scene: WelcomeScene,
    glow: Color,
    phase: Float,
) {
    val breath = (0.5f + 0.5f * sin(phase * 2.0 * PI).toFloat()).coerceIn(0f, 1f)
    when (scene) {
        WelcomeScene.MORNING_SUN -> {
            // Soft warm horizon halo breathing gently at bottom-right
            val center = Offset(size.width * 0.86f, size.height * 0.96f)
            val radius = size.height * (0.85f + breath * 0.14f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(glow.copy(alpha = 0.28f + breath * 0.10f), Color.Transparent),
                    center = center,
                    radius = radius,
                ),
                center = center,
                radius = radius,
            )
            drawLine(
                color = glow.copy(alpha = 0.25f),
                start = Offset(size.width * 0.64f, size.height * 0.84f),
                end = Offset(size.width * 0.94f, size.height * 0.84f),
                strokeWidth = 2f,
                cap = StrokeCap.Round,
            )
        }
        WelcomeScene.BRIGHT_SUN -> {
            val center = Offset(size.width * 0.86f, size.height * 0.36f)
            val radius = size.height * (0.68f + breath * 0.12f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(glow.copy(alpha = 0.24f + breath * 0.08f), Color.Transparent),
                    center = center,
                    radius = radius,
                ),
                center = center,
                radius = radius,
            )
        }
        WelcomeScene.RAIN -> {
            // 6 slow slanted whisper-thin rain lines gliding down
            val seeds = listOf(0.68f to 0.0f, 0.74f to 0.35f, 0.80f to 0.15f, 0.86f to 0.55f, 0.91f to 0.25f, 0.95f to 0.72f)
            seeds.forEach { (xf, offset) ->
                val p = (phase + offset) % 1f
                val alpha = (sin(p * PI).toFloat() * 0.34f).coerceIn(0f, 0.36f)
                val sx = size.width * xf - p * 14f
                val sy = size.height * (0.08f + p * 0.68f)
                drawLine(
                    color = glow.copy(alpha = alpha),
                    start = Offset(sx, sy),
                    end = Offset(sx - 6f, sy + 20f),
                    strokeWidth = 1.6f,
                    cap = StrokeCap.Round,
                )
            }
        }
        WelcomeScene.SNOW -> {
            val seeds = listOf(
                Triple(0.68f, 0.10f, 2.2f),
                Triple(0.75f, 0.45f, 2.8f),
                Triple(0.82f, 0.22f, 2.0f),
                Triple(0.88f, 0.66f, 2.6f),
                Triple(0.93f, 0.32f, 2.2f),
            )
            seeds.forEach { (xf, offset, r) ->
                val p = (phase + offset) % 1f
                val alpha = (sin(p * PI).toFloat() * 0.48f).coerceIn(0f, 0.5f)
                val sx = size.width * xf + sin(p * 2 * PI).toFloat() * 6f
                val sy = size.height * (0.10f + p * 0.75f)
                drawCircle(color = glow.copy(alpha = alpha), radius = r, center = Offset(sx, sy))
            }
        }
        WelcomeScene.SUNSET_GLOW, WelcomeScene.SUNSET -> {
            val center = Offset(size.width * 0.85f, size.height * 0.86f)
            val radius = size.height * (0.86f + breath * 0.12f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(glow.copy(alpha = 0.28f + breath * 0.08f), Color.Transparent),
                    center = center,
                    radius = radius,
                ),
                center = center,
                radius = radius,
            )
            drawLine(
                color = glow.copy(alpha = 0.24f),
                start = Offset(size.width * 0.66f, size.height * 0.78f),
                end = Offset(size.width * 0.94f, size.height * 0.78f),
                strokeWidth = 2.2f,
                cap = StrokeCap.Round,
            )
        }
        WelcomeScene.STARRY_NIGHT -> {
            val stars = listOf(
                Triple(0.68f, 0.24f, 0.0f),
                Triple(0.75f, 0.44f, 0.28f),
                Triple(0.82f, 0.20f, 0.52f),
                Triple(0.88f, 0.38f, 0.76f),
                Triple(0.93f, 0.62f, 0.14f),
                Triple(0.78f, 0.72f, 0.64f),
            )
            stars.forEach { (xf, yf, offset) ->
                val twinkle = 0.35f + 0.55f * (0.5f + 0.5f * sin((phase + offset) * 2.0 * PI).toFloat())
                val pos = Offset(size.width * xf, size.height * yf)
                drawCircle(color = glow.copy(alpha = twinkle * 0.22f), radius = 5.5f, center = pos)
                drawCircle(color = glow.copy(alpha = twinkle * 0.82f), radius = 1.9f, center = pos)
            }
        }
    }
}
