package com.starrim.andriodhajimi.companion

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun localReply(c: Context, question: String): String {
    val s = Tile.State(c)
    val prefs = Scenes.prefs(c)
    fun mentions(vararg terms: String) = terms.any { it in question }
    return buildList {
        if (mentions("电量","充电","耗电","电池","续航","温度","发热","烫","电源","状态","手机情况")) {
            add("电量 " + s.percent + "，" + s.power + "，电池温度 " + s.temp + "。")
            if (mentions("健康","寿命")) add("最大容量可在系统设置中搜索「电池健康」查看。")
            if (mentions("耗电","续航","发热","烫")) add("可在系统电池设置中查看耗电排行。需要追踪时，请连接电脑打开 Hajimi 手机维护页。")
        }
        if (mentions("空间","存储","清理","容量","状态","手机情况"))
            add("数据分区可用 " + s.free + "。需要清理时，先核对相册最近删除和应用内缓存。")
        if (mentions("蓝牙","配件","耳机","手表"))
            add("耳机：" + prefs.getString("alias3","未绑定") + "。手表：" + prefs.getString("alias4","未绑定") + "。绑定后可在场景页启用连接提醒。")
        if (mentions("音量","声音")) {
            val m = c.getSystemService(AudioManager::class.java)
            if (m != null) add("当前媒体音量为 " + m.getStreamVolume(AudioManager.STREAM_MUSIC) + " / " + m.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + "。")
        }
        if (mentions("自动","场景","睡觉","出门","回家","提醒")) {
            val enabled = Scenes.TITLES.indices.filter { Scenes.on(c,it) }.joinToString("、") {
                Scenes.TITLES[it] + if (it < 3) " " + Scenes.time(c,it) else ""
            }
            add(if (enabled.isBlank()) "还没有启用场景。可以到场景页编辑提醒与时间，再打开开关。" else "已开启：$enabled。")
        }
        if (mentions("桌面","组件","图标"))
            add("在概览页选择「添加小组件」。长按 Hajimi 图标可打开快捷方式。")
    }.joinToString("\n\n").ifEmpty {
        "本机可以查询电量、温度、可用空间、音量、场景和绑定配件。其他问题可自行配置外部模型。"
    }
}

@Composable
internal fun Questions() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf("试试「电池温度多少」「还有多少空间」或「开启了哪些场景」。") }
    var busy by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val prefs = Cloud.prefs(c)
    val url = remember(editing) { prefs.getString("url", "").orEmpty() }
    val model = remember(editing) { prefs.getString("name", "").orEmpty() }
    fun local(q: String) {
        if (busy) { c.hint("正在等待外部模型答复"); return }
        text = q
        reply = if (q.isBlank()) "请先输入问题" else localReply(c,q)
    }
    Panel("问问随行") {
        Detail("本机按关键词解答，离线识别只填入输入框。")
        OutlinedTextField(value = text, onValueChange = { if (it.length <= 4096) text = it },
            label = { Text("输入问题") }, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { local(text) }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("本机解答") }
            OfflineVoice(Modifier.weight(1f)) { text = it.take(4096) }
        }
        Row {
            TextButton(onClick = { local("电池温度和电量") }) { Text("检查电池") }
            TextButton(onClick = { local("我的场景") }) { Text("我的场景") }
            TextButton(onClick = { local("可用空间") }) { Text("可用空间") }
        }
        HorizontalDivider()
        SelectionContainer { Text(reply) }
    }
    Panel("外部模型  ·  可选") {
        Detail(if (url.isBlank()) "默认关闭。配置兼容 Chat Completions 的 HTTPS 服务后，可以单独发送当前文字。"
            else "已配置 $model。发送前请核对目标地址与问题，注意保护私人信息。")
        OutlinedButton(onClick = { editing = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("模型设置") }
        if (url.isNotBlank()) Button(onClick = { sending = true },
            enabled = !busy && text.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("核对后发送给模型") }
    }
    if (editing) ModelSettings(url,model) { editing = false }
    if (sending) AlertDialog(
        onDismissRequest = { sending = false },
        title = { Text("发送本次问题？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(url)
                Text("模型  $model")
                Detail("该服务将收到下方文字、模型名和认证信息。不会附带本机数据或历史对话。")
                Text(text.trim())
            }
        },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        confirmButton = {
            TextButton(onClick = {
                val q = text.trim()
                sending = false
                busy = true
                reply = "正在等待模型答复…"
                scope.launch {
                    try {
                        reply = withContext(Dispatchers.IO) {
                            runCatching { Cloud.ask(c.applicationContext,url,model,q) }
                                .getOrDefault("暂未获得答复。请检查网络、密钥、模型和服务格式。")
                        }
                    } finally { busy = false }
                }
            }) { Text("仅发送一次") }
        },
        dismissButton = { TextButton(onClick = { sending = false }) { Text("取消") } }
    )
}

@Composable
private fun ModelSettings(initialUrl: String, initialModel: String, done: () -> Unit) {
    val c = LocalContext.current
    var url by remember { mutableStateOf(initialUrl) }
    var model by remember { mutableStateOf(initialModel) }
    var token by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = done, title = { Text("外部模型") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Detail("填写完整 HTTPS 地址，不加查询参数。保存时需重填密钥。密钥由 Android Keystore 保护，不复用其他模块的凭据。")
                OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("完整接口地址") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true)
                OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text("模型名称") }, singleLine = true)
                OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text("API 密钥") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(), singleLine = true)
                if (initialUrl.isNotEmpty()) TextButton(onClick = { Cloud.clear(c); done() }) { Text("移除本机配置") }
            }
        },
        confirmButton = { TextButton(onClick = {
            runCatching { Cloud.save(c, url.trim(), model.trim(), token.trim()) }
                .onSuccess { token = ""; done(); c.hint("已保存在本机，未发送请求") }
                .onFailure { c.hint("请检查地址、模型名、密钥或系统密钥库") }
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = done) { Text("取消") } }
    )
}

@Composable
private fun OfflineVoice(modifier: Modifier, setText: (String) -> Unit) {
    val c = LocalContext.current
    val received by rememberUpdatedState(setText)
    var current by remember { mutableStateOf<SpeechRecognizer?>(null) }
    fun stop() {
        val service = current
        current = null
        service?.cancel()
        service?.destroy()
    }
    LifecycleStartEffect(Unit) { onStopOrDispose { stop() } }
    fun listen() {
        if (Build.VERSION.SDK_INT < 31 || current != null) return
        runCatching {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(c)
            current = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onResults(results: Bundle?) {
                    if (current !== recognizer) return
                    stop()
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(received)
                }
                override fun onError(error: Int) {
                    if (current !== recognizer) return
                    stop()
                    c.hint("未能完成本机识别，请检查离线语言包或输入文字")
                }
            })
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE,"zh-CN")
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
        }.onFailure { stop(); c.hint("本机语音暂不可用") }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) listen() else c.hint("未授权麦克风，可继续输入文字")
    }
    OutlinedButton(onClick = {
        when {
            current != null -> stop()
            Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(c) -> c.hint("本机没有离线语音服务")
            !Scenes.allowed(c,"RECORD_AUDIO") -> permission.launch(Manifest.permission.RECORD_AUDIO)
            else -> listen()
        }
    }, modifier = modifier) { Text(if (current != null) "取消识别" else "离线语音") }
}
