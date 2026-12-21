package com.starrim.andriodhajimi.feature.rumi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.ui.HajimiIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

@Composable
internal fun RumiCalendar(
    entries: List<MajulaEntryEntity>,
    today: LocalDate,
    selected: LocalDate?,
    onSelected: (LocalDate?) -> Unit,
    anniversaries: List<MajulaEntryEntity>,
    showHistory: Boolean,
    onHistory: (Boolean) -> Unit,
    masked: Boolean,
) {
    val zone = ZoneId.systemDefault()
    val current = YearMonth.from(today)
    var month by remember { mutableStateOf(current) }
    var expanded by remember { mutableStateOf(false) }
    var recap by remember(masked) { mutableStateOf(false) }
    val totals = remember(entries, zone) { entries.groupingBy { it.writtenOn(zone) }.eachCount() }
    val palette = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起日历" else "按日期回看")
        }
        if (anniversaries.isNotEmpty()) {
            FilterChip(
                selected = showHistory, onClick = { onHistory(!showHistory) },
                label = { Text("往年今天 · " + anniversaries.size) },
            )
        }
    }
    if (expanded) {
        Surface(color = palette.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { month = month.minusMonths(1) }) {
                        HajimiIcon(Icons.Rounded.ChevronLeft, "上个月")
                    }
                    Text(month.year.toString() + " 年 " + month.monthValue + " 月", style = MaterialTheme.typography.titleSmall)
                    IconButton(enabled = month < current, onClick = { month = month.plusMonths(1) }) {
                        HajimiIcon(Icons.Rounded.ChevronRight, "下个月")
                    }
                    TextButton(onClick = { month = current; onSelected(null) }) { Text("本月") }
                }
                Row {
                    "一二三四五六日".forEach { label ->
                        Box(Modifier.weight(1f).height(26.dp), contentAlignment = Alignment.Center) {
                            Text(label.toString(), style = MaterialTheme.typography.labelMedium, color = palette.onSurfaceVariant)
                        }
                    }
                }
                val padding = month.atDay(1).dayOfWeek.value - 1
                repeat((padding + month.lengthOfMonth() + 6) / 7) { week ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(7) { column ->
                            val day = week * 7 + column - padding + 1
                            Box(Modifier.weight(1f).height(42.dp).padding(2.dp)) {
                                if (day in 1..month.lengthOfMonth()) {
                                    val date = month.atDay(day)
                                    val count = totals[date] ?: 0
                                    val bg = when {
                                        selected == date -> palette.primary
                                        count == 0 -> Color.Transparent
                                        count == 1 -> palette.tertiary.copy(alpha = 0.12f)
                                        count == 2 -> palette.tertiary.copy(alpha = 0.22f)
                                        else -> palette.tertiary.copy(alpha = 0.33f)
                                    }
                                    Surface(
                                        color = bg,
                                        shape = if (date == today) CircleShape else RoundedCornerShape(10.dp),
                                        modifier = Modifier.matchParentSize()
                                            .semantics { contentDescription = date.toString() + "，" + count + " 条速记" }
                                            .clickable(enabled = count > 0) { onSelected(date.takeUnless { date == selected }) },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(day.toString(), style = MaterialTheme.typography.labelLarge, color = when {
                                                selected == date -> palette.onPrimary
                                                count == 0 -> palette.onSurfaceVariant.copy(alpha = 0.6f)
                                                else -> palette.onSurface
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Text("颜色越深，记录越多。点日期查看当天速记。", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (selected != null || showHistory) {
        TextButton(onClick = { onSelected(null) }) {
            Text((selected?.toString() ?: "往年今天") + " · 清除日期筛选")
        }
    }
    if (entries.isNotEmpty() && !masked) {
        TextButton(onClick = { recap = !recap }) { Text(if (recap) "收起摘录" else "本机整理近七天") }
        if (recap) {
            val lines by produceState<List<String>?>(null, entries, today) {
                value = withContext(Dispatchers.Default) { RumiRecap.summarize(entries, today, zone) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    when {
                        lines == null -> "正在整理…"
                        lines!!.isEmpty() -> "近七天没有可摘录的文字"
                        else -> "摘自速记原文，仅在本机分析"
                    },
                    color = palette.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                )
                lines?.forEach { Text("“" + it + "”", style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}
