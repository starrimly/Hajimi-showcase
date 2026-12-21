package com.starrim.andriodhajimi.feature.rumi

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

/**
 * Privacy-first city picker dialog:
 * - Supports one-shot ACCESS_COARSE_LOCATION (never background or fine GPS)
 * - Supports keyless Open-Meteo city search for any city
 * - Supports instant fallback to pure time-of-day scene without location
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RumiCityPickerDialog(
    repository: RumiRepository,
    currentCityName: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var locating by remember { mutableStateOf(false) }
    var searchResults by remember { mutableStateOf<List<CityPreset>>(emptyList()) }
    var hintMsg by remember { mutableStateOf<String?>(null) }

    fun runOneShotCoarseLocate() {
        locating = true
        hintMsg = null
        scope.launch {
            val res = repository.applyOneShotCoarseLocation()
            locating = false
            res.onSuccess { preset ->
                Toast.makeText(context, "已定位至 ${preset.name}（仅本地缓存）", Toast.LENGTH_SHORT).show()
                onDismiss()
            }.onFailure { err ->
                hintMsg = err.message ?: "无法获取粗略位置，请下方搜索任意城市"
            }
        }
    }

    val coarsePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            runOneShotCoarseLocate()
        } else {
            hintMsg = "未授予粗略定位权限，可直接搜索城市或仅按时间段显示"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择天气城市（仅保存在本地）") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                runOneShotCoarseLocate()
                            } else {
                                coarsePermLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                            }
                        },
                        enabled = !locating,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (locating) {
                            CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                        } else {
                            HajimiIcon(Icons.Rounded.MyLocation, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(5.dp))
                        Text("单次粗略定位")
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                repository.useTimeOnlyWeatherScene()
                                Toast.makeText(context, "已切换为纯时间段场景", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                        },
                    ) {
                        Text("仅按时段")
                    }
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索任意城市（中文或英文）") },
                    placeholder = { Text("例如 苏州 / 成都 / Tokyo") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                if (query.isBlank()) return@IconButton
                                searching = true
                                hintMsg = null
                                scope.launch {
                                    val res = repository.searchCities(query)
                                    searching = false
                                    res.onSuccess { list ->
                                        searchResults = list
                                        if (list.isEmpty()) hintMsg = "未找到匹配城市，可换关键词重试"
                                    }.onFailure { err ->
                                        hintMsg = err.message ?: "搜索失败，当前离线"
                                    }
                                }
                            },
                            enabled = !searching,
                        ) {
                            if (searching) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                HajimiIcon(Icons.Rounded.Search, contentDescription = "搜索城市")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!hintMsg.isNullOrBlank()) {
                    Text(
                        text = hintMsg.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (searchResults.isNotEmpty()) {
                    Text(
                        text = "搜索结果",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(6.dp)) {
                            searchResults.forEachIndexed { idx, city ->
                                if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            scope.launch {
                                                repository.selectManualCity(city)
                                                Toast.makeText(context, "天气城市已设为 ${city.name}", Toast.LENGTH_SHORT).show()
                                                onDismiss()
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(city.name, style = MaterialTheme.typography.bodyMedium)
                                        if (city.region.isNotBlank()) {
                                            Text(
                                                text = city.region,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Text(
                                        text = "选择",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "常用城市",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RumiNotionConstants.CITY_PRESETS.forEach { preset ->
                        FilterChip(
                            selected = currentCityName == preset.name,
                            onClick = {
                                scope.launch {
                                    repository.selectManualCity(preset)
                                    Toast.makeText(context, "天气城市已设为 ${preset.name}", Toast.LENGTH_SHORT).show()
                                    onDismiss()
                                }
                            },
                            label = { Text(preset.name) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
