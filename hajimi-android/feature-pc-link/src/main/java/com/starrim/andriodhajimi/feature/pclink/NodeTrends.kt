package com.starrim.andriodhajimi.feature.pclink

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class NetworkCounters(
    @SerialName("bytes_sent") val sent: Long? = null,
    @SerialName("bytes_recv") val received: Long? = null,
)

data class NodePoint(
    val time: Long, val cpu: Float, val memory: Float, val disk: Float,
    val counters: NetworkCounters?, val uptime: Long,
)

internal object NodeTrends {
    private const val LIMIT = 60

    fun advance(previous: List<NodePoint>, snapshot: VpsLiveSnapshot): VpsLiveSnapshot {
        val time = snapshot.checkedAtMillis
        if (!snapshot.reachable || time <= 0) return snapshot.copy(trend = previous)
        val last = previous.lastOrNull()
        val reset = last != null && (time < last.time ||
            snapshot.uptimeSec in 1 until last.uptime || time - last.time > 900_000)
        val point = NodePoint(time, snapshot.cpuPct, snapshot.memPct, snapshot.diskPct,
            snapshot.net, snapshot.uptimeSec)
        val points = when {
            reset -> listOf(point)
            last?.time == time -> previous
            else -> (previous + point).takeLast(LIMIT)
        }
        val recent = points.takeLast(3)
        val busy = if (recent.size < 3 || recent.last().time - recent.first().time < 30_000) emptyList()
            else listOfNotNull(
                "CPU".takeIf { recent.all { it.cpu >= 90 } },
                "内存".takeIf { recent.all { it.memory >= 90 } },
                "磁盘".takeIf { recent.all { it.disk >= 90 } },
            )
        val cards = if (busy.isEmpty()) snapshot.customCards else snapshot.customCards +
            VpsCustomCardPayload("连续高负载", busy.joinToString("、") + " ≥ 90%", "warn")
        return snapshot.copy(trend = points, customCards = cards)
    }

    fun rate(points: List<NodePoint>, sent: Boolean): Double? {
        if (points.size < 2) return null
        val before = points[points.lastIndex - 1]
        val after = points.last()
        fun count(p: NodePoint) = if (sent) p.counters?.sent else p.counters?.received
        val a = count(before) ?: return null
        val b = count(after) ?: return null
        if (a < 0 || b < a || after.time <= before.time) return null
        return (b - a).toDouble() * 1000 / (after.time - before.time) / 1024
    }
}

@Composable
internal fun NodeTrendRow(points: List<NodePoint>) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text(if (open) "收起趋势" else "资源趋势 · ${points.size} 次采样") }
    if (!open) return
    if (points.size < 2) {
        Text("等待下一次采样", style = MaterialTheme.typography.bodySmall)
        return
    }
    val colors = MaterialTheme.colorScheme
    val lineColors = listOf(colors.primary, colors.tertiary, colors.secondary)
    val series = listOf(points.map { it.cpu }, points.map { it.memory }, points.map { it.disk })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf("CPU","内存","磁盘").forEachIndexed { index, label ->
            Text(label, color = lineColors[index], style = MaterialTheme.typography.labelLarge)
        }
    }
    Canvas(Modifier.fillMaxWidth().height(84.dp).padding(vertical = 6.dp)) {
        for (level in listOf(0f,0.5f,1f)) drawLine(colors.outlineVariant,
            Offset(0f, level * size.height), Offset(size.width,level * size.height))
        series.forEachIndexed { index, values ->
            val path = Path()
            val span = (points.last().time - points.first().time).coerceAtLeast(1)
            values.forEachIndexed { i, v ->
                val x = size.width * (points[i].time - points.first().time) / span
                val y = size.height * (1 - v.coerceIn(0f,100f) / 100)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, lineColors[index], style = Stroke(width = 2.dp.toPx()))
        }
    }
    val up = NodeTrends.rate(points,true)
    val down = NodeTrends.rate(points,false)
    Text(if (up != null && down != null) "上传 %.1f · 下载 %.1f KiB/s".format(up,down)
         else "暂无可比较的流量数据", style = MaterialTheme.typography.bodySmall)
}
