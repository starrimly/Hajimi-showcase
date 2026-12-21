package com.starrim.andriodhajimi

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** 深浅模式：跟随系统 / 浅色 / 深色。 */
enum class HajimiDarkMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

/** 主题配色：动态取色 + 薄荷 / 杏 / 雾蓝 / 丁香四套手动主题。 */
enum class HajimiPalette(val label: String, val preview: Color) {
    DYNAMIC("动态取色", Color(0xFF5A6470)),
    MINT("薄荷", Color(0xFF2F7D6A)),
    APRICOT("杏", Color(0xFFC26A3C)),
    MIST("雾蓝", Color(0xFF4C6E8F)),
    LILAC("丁香", Color(0xFF7A6795)),
}

data class HajimiAppearanceConfig(
    val darkMode: HajimiDarkMode = HajimiDarkMode.SYSTEM,
    val palette: HajimiPalette = HajimiPalette.DYNAMIC,
)

/**
 * 外观持久化：SharedPreferences 存储 + StateFlow 即时广播，
 * 修改后无需重启即时生效。
 */
object HajimiAppearanceStore {
    private const val PREFS_NAME = "hajimi_appearance"
    private const val KEY_DARK_MODE = "dark_mode"
    private const val KEY_PALETTE = "palette"

    private var initialized = false

    val configFlow = kotlinx.coroutines.flow.MutableStateFlow(HajimiAppearanceConfig())

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        configFlow.value = read(context.applicationContext)
    }

    fun update(context: Context, config: HajimiAppearanceConfig) {
        configFlow.value = config
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DARK_MODE, config.darkMode.name)
            .putString(KEY_PALETTE, config.palette.name)
            .apply()
    }

    private fun read(context: Context): HajimiAppearanceConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getString(KEY_DARK_MODE, null)
            ?.let { runCatching { HajimiDarkMode.valueOf(it) }.getOrNull() }
            ?: HajimiDarkMode.SYSTEM
        val palette = prefs.getString(KEY_PALETTE, null)
            ?.let { runCatching { HajimiPalette.valueOf(it) }.getOrNull() }
            ?: HajimiPalette.DYNAMIC
        return HajimiAppearanceConfig(mode, palette)
    }
}

/** 外观设置卡片：深浅模式 + 主题配色，供设置页内嵌使用。 */
@Composable
fun AppearanceSettings() {
    val context = LocalContext.current
    val config by HajimiAppearanceStore.configFlow.collectAsState()

    Text(
        text = "深浅模式",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HajimiDarkMode.entries.forEach { mode ->
            FilterChip(
                selected = config.darkMode == mode,
                onClick = {
                    HajimiAppearanceStore.update(
                        context,
                        config.copy(darkMode = mode),
                    )
                },
                label = { Text(mode.label) },
            )
        }
    }
    Text(
        text = "主题配色",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HajimiPalette.entries.forEach { palette ->
            FilterChip(
                selected = config.palette == palette,
                onClick = {
                    HajimiAppearanceStore.update(
                        context,
                        config.copy(palette = palette),
                    )
                },
                label = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(palette.preview, CircleShape),
                        )
                        Text(palette.label)
                    }
                },
            )
        }
    }
    if (config.palette == HajimiPalette.DYNAMIC &&
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S
    ) {
        Text(
            text = "当前系统低于 Android 12，动态取色将回退为默认配色",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
