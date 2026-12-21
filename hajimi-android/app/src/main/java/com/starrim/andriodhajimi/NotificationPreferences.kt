package com.starrim.andriodhajimi

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.*

internal class NotificationPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("notification_policy", Context.MODE_PRIVATE)
    val delaySeconds get() = prefs.getInt("delay", 12).coerceIn(3, 120)
    fun load() = AlertPolicy(
        quiet = prefs.getBoolean("quiet", false),
        startHour = prefs.getInt("start", 23),
        endHour = prefs.getInt("end", 7),
        reduceWhenPresent = prefs.getBoolean("at_pc", true),
        conditions = AlertKind.entries.associateWith { kind ->
            val name = prefs.getString("when_" + kind.name, null)
            RuleCondition.entries.firstOrNull { it.name == name } ?: RuleCondition.ALWAYS
        },
        rules = AlertKind.entries.associateWith {
            val name = prefs.getString("rule_" + it.name, null)
            Delivery.entries.firstOrNull { d -> d.name == name } ?: Delivery.NORMAL
        },
    )
    fun save(p: AlertPolicy, delay: Int) {
        prefs.edit().apply {
            putInt("delay", delay)
            putBoolean("quiet", p.quiet)
            putInt("start", p.startHour)
            putInt("end", p.endHour)
            putBoolean("at_pc", p.reduceWhenPresent)
            p.conditions.forEach { (k, v) -> putString("when_" + k.name, v.name) }
            p.rules.forEach { (k, v) -> putString("rule_" + k.name, v.name) }
        }.apply()
    }
}

@Composable
internal fun NotificationRules() {
    val context = LocalContext.current
    val pref = remember { NotificationPreferences(context) }
    var p by remember { mutableStateOf(pref.load()) }
    var seconds by remember { mutableIntStateOf(pref.delaySeconds) }
    var expanded by remember { mutableStateOf(false) }
    fun change(next: AlertPolicy) { p = next; pref.save(p, seconds) }
    @Composable fun choice(name: String, current: String, values: List<String>, pick: (Int) -> Unit) {
        var open by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f))
            Box {
                TextButton(onClick = { open = true }) { Text(current + " ▾") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    values.forEachIndexed { i,v -> DropdownMenuItem(text = { Text(v) }, onClick = { pick(i); open = false }) }
                }
            }
        }
    }
    @Composable fun toggle(name: String, checked: Boolean, change: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f))
            Switch(checked, onCheckedChange = change)
        }
    }
    val delays = listOf(3, 12, 30, 60, 120)
    choice("断线多久后提醒", "$seconds 秒", delays.map { "$it 秒" }) {
        seconds = delays[it]; pref.save(p, seconds)
    }
    toggle("电脑使用中只记录完成和电量消息", p.reduceWhenPresent) { change(p.copy(reduceWhenPresent = it)) }
    toggle("定时静音", p.quiet) { change(p.copy(quiet = it)) }
    if (p.quiet) {
        val hours = (0..23).map { it.toString().padStart(2,'0') + ":00" }
        choice("开始", hours[p.startHour], hours) { change(p.copy(startHour=it)) }
        choice("结束", hours[p.endHour], hours) { change(p.copy(endHour=it)) }
        if (p.startHour == p.endHour) Text("起止时间相同，静音未生效", color = MaterialTheme.colorScheme.error)
    }
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起规则" else "按事件设置自动操作") }
    if (expanded) {
        AlertKind.entries.forEach { kind ->
            choice(kind.label, p.rules.getValue(kind).label, Delivery.entries.map { it.label }) {
                change(p.copy(rules = p.rules + (kind to Delivery.entries[it])))
            }
            if (p.rules[kind] != Delivery.NORMAL) {
                choice("生效条件", p.conditions.getValue(kind).label, RuleCondition.entries.map { it.label }) {
                    change(p.copy(conditions = p.conditions + (kind to RuleCondition.entries[it])))
                }
            }
        }
        Text("静默通知保留在通知栏。只记入历史的事件可在铃铛中查看。新规则从下一条消息生效。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
