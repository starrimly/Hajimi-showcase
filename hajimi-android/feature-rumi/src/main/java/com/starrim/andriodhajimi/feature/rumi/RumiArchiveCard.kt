package com.starrim.andriodhajimi.feature.rumi

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

private enum class ArchiveAction(val label: String) {
    BACKUP("加密备份"), RESTORE("合并恢复"), MARKDOWN("导出 Markdown"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RumiArchiveCard(repository: RumiRepository) {
    var action by remember { mutableStateOf<ArchiveAction?>(null) }
    var busy by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf<CharArray?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { key?.fill('\u0000') } }

    fun run(option: ArchiveAction, uri: Uri?) {
        val password = key
        key = null
        if (uri == null || busy || (password == null && option != ArchiveAction.MARKDOWN)) {
            if (uri != null && !busy) {
                Toast.makeText(context, "页面已重新打开，请重新输入口令并选择文件", Toast.LENGTH_LONG).show()
            }
            password?.fill('\u0000')
            return
        }
        busy = true
        scope.launch {
            val msg = try {
                when (option) {
                    ArchiveAction.BACKUP -> {
                        repository.archive.backup(uri, checkNotNull(password))
                        "加密备份已完成"
                    }
                    ArchiveAction.RESTORE -> {
                        val count = repository.archive.restore(uri, checkNotNull(password))
                        "已补回 " + count + " 项记录和照片，已有内容保持不变"
                    }
                    ArchiveAction.MARKDOWN -> {
                        repository.archive.markdown(uri)
                        "速记文本已导出"
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (option == ArchiveAction.RESTORE) "恢复失败，请检查口令和文件完整性" else "导出失败，请检查存储空间和文件权限"
            } finally {
                password?.fill('\u0000')
                busy = false
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        run(ArchiveAction.BACKUP, it)
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        run(ArchiveAction.RESTORE, it)
    }
    val markdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) {
        run(ArchiveAction.MARKDOWN, it)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("本地数据", style = MaterialTheme.typography.titleMedium)
            Text("备份包括速记、照片、作息、检视、待办和灵感。不含账号、密钥或同步队列。",
                style = MaterialTheme.typography.bodySmall)
            FlowRow {
                ArchiveAction.entries.forEach { option ->
                    TextButton(onClick = { action = option }, enabled = !busy) { Text(option.label) }
                }
            }
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
    action?.let { option ->
        val needsKey = option != ArchiveAction.MARKDOWN
        var password by remember(option) { mutableStateOf("") }
        var repeat by remember(option) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { action = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(option.label) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when (option) {
                        ArchiveAction.BACKUP -> "请设置 10 至 128 位口令，忘记后无法恢复。备份总量上限 512 MiB，文字数据合计 16 MiB，单条 512 KiB。"
                        ArchiveAction.RESTORE -> "仅补回本机缺少的记录，保留已有条目和删除标记。不自动发送到 Notion。"
                        ArchiveAction.MARKDOWN -> "导出全部未删除的速记文字，包括身体备注。文件不加密，不包含照片。请选择可信的保存位置。"
                    })
                    if (needsKey) {
                        OutlinedTextField(
                            value = password, onValueChange = { if (it.length <= 128) password = it },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(), singleLine = true,
                            label = { Text("备份口令") },
                        )
                        if (option == ArchiveAction.BACKUP) {
                            OutlinedTextField(
                                value = repeat, onValueChange = { if (it.length <= 128) repeat = it },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                visualTransformation = PasswordVisualTransformation(), singleLine = true,
                                isError = repeat.isNotEmpty() && repeat != password,
                                label = { Text("再次输入") },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                FilledTonalButton(
                    enabled = !needsKey || (password.isNotBlank() && password.length >= 10 &&
                        (option == ArchiveAction.RESTORE || password == repeat)),
                    onClick = {
                        key = if (needsKey) password.toCharArray() else null
                        action = null
                        runCatching {
                            val name = "Rumi-" + LocalDate.now()
                            when (option) {
                                ArchiveAction.BACKUP -> backup.launch(name + ".hjr")
                                ArchiveAction.RESTORE -> restore.launch(arrayOf("*/*"))
                                ArchiveAction.MARKDOWN -> markdown.launch(name + ".md")
                            }
                        }.onFailure {
                            key?.fill('\u0000')
                            key = null
                            Toast.makeText(context, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text(if (option == ArchiveAction.RESTORE) "选择备份" else "选择位置") }
            },
            dismissButton = { TextButton(onClick = { action = null }) { Text("取消") } },
        )
    }
}
