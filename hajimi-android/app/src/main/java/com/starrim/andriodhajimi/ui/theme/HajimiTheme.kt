package com.starrim.andriodhajimi.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.HajimiAppearanceConfig
import com.starrim.andriodhajimi.HajimiDarkMode
import com.starrim.andriodhajimi.HajimiPalette

// Fallback palettes for Android 9–11 (动态取色不可用时的默认「晨昏纸感」).
private val DawnPaperLightColors = lightColorScheme(
    primary = Color(0xFFB84A58),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF6E6E8),
    onPrimaryContainer = Color(0xFF5A1D26),
    secondary = Color(0xFF566B60),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6EEE9),
    onSecondaryContainer = Color(0xFF23332B),
    tertiary = Color(0xFF8B6E4E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF3EBE1),
    onTertiaryContainer = Color(0xFF42311E),
    background = Color(0xFFF7F5F0),
    onBackground = Color(0xFF2C2C2A),
    surface = Color(0xFFF7F5F0),
    onSurface = Color(0xFF2C2C2A),
    surfaceVariant = Color(0xFFEEEAE2),
    onSurfaceVariant = Color(0xFF6B6963),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF2EFE9),
    surfaceContainerHigh = Color(0xFFEBE7DF),
    surfaceContainerHighest = Color(0xFFE3DED4),
    outline = Color(0xFFC8C3B8),
    outlineVariant = Color(0xFFE4E0D8),
    error = Color(0xFFA84242),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E5E5),
    onErrorContainer = Color(0xFF5B1F1F),
)

private val DuskCharcoalDarkColors = darkColorScheme(
    primary = Color(0xFFD97C89),
    onPrimary = Color(0xFF2D0D12),
    primaryContainer = Color(0xFF3A2126),
    onPrimaryContainer = Color(0xFFF4D9DD),
    secondary = Color(0xFF8AA896),
    onSecondary = Color(0xFF15241C),
    secondaryContainer = Color(0xFF212E27),
    onSecondaryContainer = Color(0xFFD2E3D9),
    tertiary = Color(0xFFC4A782),
    onTertiary = Color(0xFF2B2012),
    tertiaryContainer = Color(0xFF332A1F),
    onTertiaryContainer = Color(0xFFEDE0CE),
    background = Color(0xFF141619),
    onBackground = Color(0xFFE6E4DF),
    surface = Color(0xFF141619),
    onSurface = Color(0xFFE6E4DF),
    surfaceVariant = Color(0xFF22262C),
    onSurfaceVariant = Color(0xFF9A9891),
    surfaceContainerLowest = Color(0xFF181B20),
    surfaceContainerLow = Color(0xFF1C1F24),
    surfaceContainer = Color(0xFF22262C),
    surfaceContainerHigh = Color(0xFF282D34),
    surfaceContainerHighest = Color(0xFF313740),
    outline = Color(0xFF4B505A),
    outlineVariant = Color(0xFF2B3038),
    error = Color(0xFFD97B7B),
    onError = Color(0xFF321010),
    errorContainer = Color(0xFF3B2222),
    onErrorContainer = Color(0xFFF5D8D8),
)

// —— 薄荷 · Mint ——
private val MintLightColors = lightColorScheme(
    primary = Color(0xFF2F7D6A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFCCF0E3),
    onPrimaryContainer = Color(0xFF0A352B),
    secondary = Color(0xFF4E635A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD5E8DD),
    onSecondaryContainer = Color(0xFF1A2B24),
    tertiary = Color(0xFF7C6F4A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF3ECD3),
    onTertiaryContainer = Color(0xFF3A341B),
    background = Color(0xFFF4F8F4),
    onBackground = Color(0xFF252B27),
    surface = Color(0xFFF4F8F4),
    onSurface = Color(0xFF252B27),
    surfaceVariant = Color(0xFFE1E9E3),
    onSurfaceVariant = Color(0xFF606B63),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEFF4EF),
    surfaceContainerHigh = Color(0xFFE8EEE8),
    surfaceContainerHighest = Color(0xFFE2E8E1),
    outline = Color(0xFF8FA095),
    outlineVariant = Color(0xFFD3DED5),
    error = Color(0xFFA84242),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E5E5),
    onErrorContainer = Color(0xFF5B1F1F),
)

private val MintDarkColors = darkColorScheme(
    primary = Color(0xFF8FD6BC),
    onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF1F4A3D),
    onPrimaryContainer = Color(0xFFB2F1D9),
    secondary = Color(0xFFA6C7B6),
    onSecondary = Color(0xFF1C352B),
    secondaryContainer = Color(0xFF2E4A3F),
    onSecondaryContainer = Color(0xFFC6E5D5),
    tertiary = Color(0xFFD3C79E),
    onTertiary = Color(0xFF39321A),
    tertiaryContainer = Color(0xFF4A4530),
    onTertiaryContainer = Color(0xFFEFE9C4),
    background = Color(0xFF121714),
    onBackground = Color(0xFFDDE4DD),
    surface = Color(0xFF121714),
    onSurface = Color(0xFFDDE4DD),
    surfaceVariant = Color(0xFF3A453E),
    onSurfaceVariant = Color(0xFFB0BBB1),
    surfaceContainerLowest = Color(0xFF161B18),
    surfaceContainerLow = Color(0xFF1A1F1C),
    surfaceContainer = Color(0xFF212622),
    surfaceContainerHigh = Color(0xFF272C27),
    surfaceContainerHighest = Color(0xFF303630),
    outline = Color(0xFF54685C),
    outlineVariant = Color(0xFF2B3330),
    error = Color(0xFFD97B7B),
    onError = Color(0xFF321010),
    errorContainer = Color(0xFF3B2222),
    onErrorContainer = Color(0xFFF5D8D8),
)

// —— 杏 · Apricot ——
private val ApricotLightColors = lightColorScheme(
    primary = Color(0xFFC26A3C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFCDCC5),
    onPrimaryContainer = Color(0xFF4A2410),
    secondary = Color(0xFF6E5B4A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF2E2D3),
    onSecondaryContainer = Color(0xFF2A1E13),
    tertiary = Color(0xFF5E7281),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFDCE9F2),
    onTertiaryContainer = Color(0xFF25323C),
    background = Color(0xFFF9F6F1),
    onBackground = Color(0xFF2B2723),
    surface = Color(0xFFF9F6F1),
    onSurface = Color(0xFF2B2723),
    surfaceVariant = Color(0xFFEDE5DB),
    onSurfaceVariant = Color(0xFF6D645B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF2EDE5),
    surfaceContainerHigh = Color(0xFFEDE6DB),
    surfaceContainerHighest = Color(0xFFE6DED2),
    outline = Color(0xFFC6BBAD),
    outlineVariant = Color(0xFFE5DCD0),
    error = Color(0xFFA84242),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E5E5),
    onErrorContainer = Color(0xFF5B1F1F),
)

private val ApricotDarkColors = darkColorScheme(
    primary = Color(0xFFF2B48C),
    onPrimary = Color(0xFF54220C),
    primaryContainer = Color(0xFF6E3A1D),
    onPrimaryContainer = Color(0xFFFFDCC2),
    secondary = Color(0xFFD9BFA6),
    onSecondary = Color(0xFF3B2C1E),
    secondaryContainer = Color(0xFF544331),
    onSecondaryContainer = Color(0xFFF2E2D3),
    tertiary = Color(0xFFB4CCDD),
    onTertiary = Color(0xFF26333D),
    tertiaryContainer = Color(0xFF3C4A55),
    onTertiaryContainer = Color(0xFFD8E6F1),
    background = Color(0xFF171310),
    onBackground = Color(0xFFEBE3DB),
    surface = Color(0xFF171310),
    onSurface = Color(0xFFEBE3DB),
    surfaceVariant = Color(0xFF473F35),
    onSurfaceVariant = Color(0xFFB5AC9F),
    surfaceContainerLowest = Color(0xFF1B1815),
    surfaceContainerLow = Color(0xFF201C19),
    surfaceContainer = Color(0xFF27221E),
    surfaceContainerHigh = Color(0xFF2D2823),
    surfaceContainerHighest = Color(0xFF36302B),
    outline = Color(0xFF6B5F51),
    outlineVariant = Color(0xFF332C25),
    error = Color(0xFFD97B7B),
    onError = Color(0xFF321010),
    errorContainer = Color(0xFF3B2222),
    onErrorContainer = Color(0xFFF5D8D8),
)

// —— 雾蓝 · Mist ——
private val MistLightColors = lightColorScheme(
    primary = Color(0xFF4C6E8F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E2F2),
    onPrimaryContainer = Color(0xFF24384D),
    secondary = Color(0xFF5B6470),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDAE1EA),
    onSecondaryContainer = Color(0xFF20262E),
    tertiary = Color(0xFF7A6B8C),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE9E2F3),
    onTertiaryContainer = Color(0xFF362E47),
    background = Color(0xFFF3F6FA),
    onBackground = Color(0xFF232830),
    surface = Color(0xFFF3F6FA),
    onSurface = Color(0xFF232830),
    surfaceVariant = Color(0xFFE0E6EF),
    onSurfaceVariant = Color(0xFF5C6673),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEDF1F7),
    surfaceContainerHigh = Color(0xFFE6EAF1),
    surfaceContainerHighest = Color(0xFFDFE4EC),
    outline = Color(0xFF96A0AE),
    outlineVariant = Color(0xFFD7DEE8),
    error = Color(0xFFA84242),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E5E5),
    onErrorContainer = Color(0xFF5B1F1F),
)

private val MistDarkColors = darkColorScheme(
    primary = Color(0xFFA9C6E8),
    onPrimary = Color(0xFF19324A),
    primaryContainer = Color(0xFF35506C),
    onPrimaryContainer = Color(0xFFC9E0FB),
    secondary = Color(0xFFBFC8D7),
    onSecondary = Color(0xFF232A35),
    secondaryContainer = Color(0xFF353E4B),
    onSecondaryContainer = Color(0xFFD6DEEA),
    tertiary = Color(0xFFD3C2E8),
    onTertiary = Color(0xFF332B47),
    tertiaryContainer = Color(0xFF4A3F63),
    onTertiaryContainer = Color(0xFFE5DEF8),
    background = Color(0xFF121519),
    onBackground = Color(0xFFDCE1E9),
    surface = Color(0xFF121519),
    onSurface = Color(0xFFDCE1E9),
    surfaceVariant = Color(0xFF3B4450),
    onSurfaceVariant = Color(0xFFB3BAC5),
    surfaceContainerLowest = Color(0xFF16191E),
    surfaceContainerLow = Color(0xFF1A1E23),
    surfaceContainer = Color(0xFF20242A),
    surfaceContainerHigh = Color(0xFF262B31),
    surfaceContainerHighest = Color(0xFF30353C),
    outline = Color(0xFF5D6774),
    outlineVariant = Color(0xFF2B323B),
    error = Color(0xFFD97B7B),
    onError = Color(0xFF321010),
    errorContainer = Color(0xFF3B2222),
    onErrorContainer = Color(0xFFF5D8D8),
)

// —— 丁香 · Lilac ——
private val LilacLightColors = lightColorScheme(
    primary = Color(0xFF7A6795),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6DEFA),
    onPrimaryContainer = Color(0xFF3A2D55),
    secondary = Color(0xFF615C70),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE5E1F0),
    onSecondaryContainer = Color(0xFF2C2838),
    tertiary = Color(0xFF8A6470),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFADCE6),
    onTertiaryContainer = Color(0xFF46283B),
    background = Color(0xFFF7F5FB),
    onBackground = Color(0xFF27242F),
    surface = Color(0xFFF7F5FB),
    onSurface = Color(0xFF27242F),
    surfaceVariant = Color(0xFFE5E1EF),
    onSurfaceVariant = Color(0xFF66627A),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF0ECF7),
    surfaceContainerHigh = Color(0xFFEAE6F1),
    surfaceContainerHighest = Color(0xFFE3DFEC),
    outline = Color(0xFF9C96B3),
    outlineVariant = Color(0xFFD9D5E7),
    error = Color(0xFFA84242),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF7E5E5),
    onErrorContainer = Color(0xFF5B1F1F),
)

private val LilacDarkColors = darkColorScheme(
    primary = Color(0xFFC3B4E8),
    onPrimary = Color(0xFF3A2B5C),
    primaryContainer = Color(0xFF5B4A80),
    onPrimaryContainer = Color(0xFFDFD6FA),
    secondary = Color(0xFFCBC6D8),
    onSecondary = Color(0xFF2A2636),
    secondaryContainer = Color(0xFF403B4E),
    onSecondaryContainer = Color(0xFFE1DCEE),
    tertiary = Color(0xFFF0BAD1),
    onTertiary = Color(0xFF48263E),
    tertiaryContainer = Color(0xFF613C55),
    onTertiaryContainer = Color(0xFFFFD8EA),
    background = Color(0xFF15131A),
    onBackground = Color(0xFFE4E0EE),
    surface = Color(0xFF15131A),
    onSurface = Color(0xFFE4E0EE),
    surfaceVariant = Color(0xFF403B4E),
    onSurfaceVariant = Color(0xFFB7B2C6),
    surfaceContainerLowest = Color(0xFF19171F),
    surfaceContainerLow = Color(0xFF1E1B24),
    surfaceContainer = Color(0xFF24212A),
    surfaceContainerHigh = Color(0xFF2A2731),
    surfaceContainerHighest = Color(0xFF33303B),
    outline = Color(0xFF5D576E),
    outlineVariant = Color(0xFF2C2935),
    error = Color(0xFFD97B7B),
    onError = Color(0xFF321010),
    errorContainer = Color(0xFF3B2222),
    onErrorContainer = Color(0xFFF5D8D8),
)

private fun TextStyle.withTabularNums(): TextStyle = copy(fontFeatureSettings = "tnum")

/**
 * 卡片圆角规范：顶层主卡 18dp、内嵌子卡 12dp、胶囊/徽章 10dp。
 * 所有首页/哨塔卡片统一引用，避免 14/16/20dp 混用造成视觉碎片感。
 */
object HajimiCorners {
    val MainCard = RoundedCornerShape(18.dp)
    val SubCard = RoundedCornerShape(12.dp)
    val Capsule = RoundedCornerShape(10.dp)
}

/**
 * 语义状态色：在线绿 / 暖琥珀警告 / 危急红。
 * 浅色主题用中等饱和深字，深色主题用提亮浅字，保证深浅模式下都可读、不刺眼。
 */
data class HajimiStatusColors(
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

val LocalHajimiStatusColors = staticCompositionLocalOf { DawnStatusColors }

@Composable
fun hajimiStatusColors(): HajimiStatusColors = LocalHajimiStatusColors.current

private val BaseTypo = Typography()
private val HajimiTypography = Typography(
    displayLarge = BaseTypo.displayLarge.withTabularNums(),
    displayMedium = BaseTypo.displayMedium.withTabularNums(),
    displaySmall = BaseTypo.displaySmall.withTabularNums(),
    headlineLarge = BaseTypo.headlineLarge.withTabularNums(),
    headlineMedium = BaseTypo.headlineMedium.withTabularNums(),
    headlineSmall = BaseTypo.headlineSmall.withTabularNums(),
    titleLarge = BaseTypo.titleLarge.withTabularNums(),
    titleMedium = BaseTypo.titleMedium.withTabularNums(),
    titleSmall = BaseTypo.titleSmall.withTabularNums(),
    bodyLarge = BaseTypo.bodyLarge.withTabularNums(),
    bodyMedium = BaseTypo.bodyMedium.withTabularNums(),
    bodySmall = BaseTypo.bodySmall.withTabularNums(),
    labelLarge = BaseTypo.labelLarge.withTabularNums(),
    labelMedium = BaseTypo.labelMedium.withTabularNums(),
    labelSmall = BaseTypo.labelSmall.withTabularNums(),
)

/**
 * 主题入口：根据外观配置（深浅模式 + 配色）解析 ColorScheme。
 * 动态取色仅 Android 12+ 可用，低版本回退「晨昏纸感」静态色板。
 */
@Composable
fun HajimiTheme(
    appearance: HajimiAppearanceConfig = HajimiAppearanceConfig(),
    content: @Composable () -> Unit,
) {
    val darkTheme = when (appearance.darkMode) {
        HajimiDarkMode.LIGHT -> false
        HajimiDarkMode.DARK -> true
        HajimiDarkMode.SYSTEM -> isSystemInDarkTheme()
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val colorScheme = when (appearance.palette) {
        HajimiPalette.DYNAMIC -> when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && darkTheme ->
                dynamicDarkColorScheme(context)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                dynamicLightColorScheme(context)
            darkTheme -> DuskCharcoalDarkColors
            else -> DawnPaperLightColors
        }
        HajimiPalette.MINT -> if (darkTheme) MintDarkColors else MintLightColors
        HajimiPalette.APRICOT -> if (darkTheme) ApricotDarkColors else ApricotLightColors
        HajimiPalette.MIST -> if (darkTheme) MistDarkColors else MistLightColors
        HajimiPalette.LILAC -> if (darkTheme) LilacDarkColors else LilacLightColors
    }
    val statusColors = if (darkTheme) DuskStatusColors else DawnStatusColors
    CompositionLocalProvider(
        LocalHajimiStatusColors provides statusColors,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = HajimiTypography,
            content = content,
        )
    }
}
