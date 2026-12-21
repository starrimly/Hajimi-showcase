package com.starrim.andriodhajimi.feature.rumi

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.starrim.andriodhajimi.ui.HajimiIcon

private fun voiceIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)

@Composable
internal fun RumiVoiceInput(visible: Boolean, enabled: Boolean, onText: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val receive by rememberUpdatedState(onText)
    var session by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var askSystem by remember { mutableStateOf(false) }
    var finishing by remember { mutableStateOf(false) }
    fun cancel() {
        val active = session
        session = null
        finishing = false
        active?.cancel()
        active?.destroy()
    }
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) cancel()
        }
        lifecycle.addObserver(listener)
        onDispose { lifecycle.removeObserver(listener); cancel() }
    }
    val system = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let(receive)
        }
    }

    fun startLocal() {
        if (Build.VERSION.SDK_INT < 31 || session != null) return
        runCatching {
            val service = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            session = service
            service.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onEndOfSpeech() { if (session === service) finishing = true }
                override fun onResults(results: Bundle?) {
                    if (session !== service) return
                    cancel()
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) receive(text)
                }
                override fun onError(error: Int) {
                    if (session !== service) return
                    cancel()
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        Toast.makeText(context, "没听清，请再说一次", Toast.LENGTH_SHORT).show()
                    } else askSystem = true
                }
            })
            service.startListening(voiceIntent())
        }.onFailure { cancel(); askSystem = true }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startLocal() else Toast.makeText(context, "未开启麦克风，仍可手动输入", Toast.LENGTH_SHORT).show()
    }
    // Keep the result launcher registered when the privacy shield covers a backgrounded draft.
    if (!visible) return
    TextButton(enabled = enabled, onClick = {
        when {
            finishing -> cancel()
            session != null -> { finishing = true; session?.stopListening() }
            Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context) -> askSystem = true
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> startLocal()
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }) {
        HajimiIcon(if (session == null) Icons.Rounded.Mic else Icons.Rounded.Stop, null)
        Text(when {
            finishing -> "取消识别"
            session != null -> "结束录音"
            else -> "语音"
        })
    }
    if (askSystem) {
        AlertDialog(
            onDismissRequest = { askSystem = false },
            title = { Text("改用系统语音输入？") },
            text = { Text("设备端识别暂不可用。系统识别应用可能联网处理语音。识别结果会填入草稿，保存前可以修改。") },
            confirmButton = {
                TextButton(onClick = {
                    askSystem = false
                    runCatching { system.launch(voiceIntent()) }.onFailure {
                        Toast.makeText(context, "没有可用的语音输入应用", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("本次使用") }
            },
            dismissButton = { TextButton(onClick = { askSystem = false }) { Text("取消") } },
        )
    }
}
