package com.starrim.andriodhajimi.feature.pclink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** PC -> 手机 module_event 剪辑板消息。 */
@Serializable
data class ModuleEventEnvelope(
    val type: String = "",
    val module: String = "",
    val action: String = "",
    val payload: JsonObject? = null,
)

@Serializable
data class ClipboardPayload(
    val text: String = "",
    @SerialName("sent_at")
    val sentAt: Long = 0L,
    @SerialName("origin_device")
    val originDevice: String = "",
    val hash: String = "",
)

/**
 * 跨端剪贴板预览。
 *
 * 出于隐私考虑只保存「截断后的短预览 + 长度 + 来源 + 时间」，不长期缓存剪贴板正文。
 */
data class ClipboardPreview(
    val text: String,
    val originDevice: String,
    val capturedAtMillis: Long,
    val fromPc: Boolean,
    val totalChars: Int,
) {
    val maskedText: String
        get() = if (text.length <= MASK_KEEP) {
            "•".repeat(text.length.coerceAtLeast(1))
        } else {
            text.take(MASK_KEEP) + "•".repeat(6)
        }

    companion object {
        const val PREVIEW_CHARS = 96
        private const val MASK_KEEP = 12

        fun of(text: String, originDevice: String, fromPc: Boolean, nowMillis: Long): ClipboardPreview {
            val trimmed = text.trim()
            return ClipboardPreview(
                text = trimmed.take(PREVIEW_CHARS),
                originDevice = originDevice,
                capturedAtMillis = nowMillis,
                fromPc = fromPc,
                totalChars = trimmed.length,
            )
        }
    }
}

/**
 * 安全剪贴板总线：
 * - 解析 PC 推送的 `{"type":"module_event","module":"clipboard","action":"push","payload":{...}}`
 * - 按用户开关写入系统剪贴板，并用内容摘要去重防止 PC 与手机互相回环推送。
 * - 提供向 PC 推送本机剪贴板内容的方法，供首页 PC 卡片一键调用。
 * - 快捷复制数据短期驻留内存，历史由用户控制，收藏才在本机加密保存。
 */
class ClipboardBridge(
    context: Context,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
    internal val appContext = context.applicationContext
    internal val shelf = ClipboardShelf(appContext)
    @Volatile private var peer: String? = null
    private val preferences = appContext.getSharedPreferences("hajimi_clipboard", Context.MODE_PRIVATE)
    private val clipboardManager = appContext.getSystemService(ClipboardManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var writeEnabled: Boolean = preferences.getBoolean("sync", true)

    @Volatile
    private var lastAppliedDigest: String? = null

    @Volatile
    private var lastAppliedAtMillis: Long = 0L

    /** 最近一次从 PC 收到的剪贴板正文，仅驻留内存，用于「复制电脑内容」按钮。 */
    @Volatile
    private var lastIncomingText: String? = null

    internal val previews = kotlinx.coroutines.flow.MutableStateFlow<ClipboardPreview?>(null)

    /**
     * 预览状态变更回调（在主线程触发）。
     * 使用可变属性而非 StateFlow，避免为边缘能力引入额外协程依赖。
     */
    @Volatile
    var onPreviewChanged: ((ClipboardPreview) -> Unit)? = null

    private val expirePreview = Runnable {
        lastIncomingText = null
        previews.value = null
    }

    @Synchronized
    internal fun bindPeer(fingerprint: String?) {
        if (peer == fingerprint) return
        peer = fingerprint
        mainHandler.removeCallbacks(expirePreview)
        expirePreview.run()
        lastAppliedDigest = null
        shelf.bind(fingerprint)
    }

    /** 用户开关：是否允许 PC 写入本机剪贴板。 */
    @Synchronized
    fun setWriteEnabled(enabled: Boolean) {
        writeEnabled = enabled
        preferences.edit().putBoolean("sync", enabled).apply()
        if (!enabled) {
            lastAppliedDigest = null
            expirePreview.run()
            shelf.clearRecent()
        }
    }

    fun isWriteEnabled(): Boolean = writeEnabled

    fun latestPreview(): ClipboardPreview? = previews.value

    /**
     * 尝试解析并应用一条 WebSocket 文本消息。
     *
     * @return 应用成功返回 true；非剪贴板事件、开关关闭或重复回环返回 false。
     */
    @Synchronized
    fun handleIncomingText(raw: String): Boolean {
        val envelope = parseEnvelope(raw) ?: return false
        if (envelope.type != "module_event") return false
        if (!envelope.module.equals("clipboard", ignoreCase = true)) return false
        if (!envelope.action.equals("push", ignoreCase = true)) return false
        if (!writeEnabled) return false

        val payload = envelope.payload ?: return false
        val text = (payload["text"] as? JsonPrimitive)?.contentOrNullSafe().orEmpty()
        if (text.isBlank()) return false
        if (text.length > MAX_CLIPBOARD_CHARS) return false

        val now = System.currentTimeMillis()
        // Deduplicate locally, without reading the phone's clipboard on a background push.
        val incomingDigest = digestOf(text)
        if (incomingDigest == lastAppliedDigest && now - lastAppliedAtMillis in 0L until LOOP_GUARD_WINDOW_MS) {
            return false
        }
        val origin = (payload["origin_device"] as? JsonPrimitive)?.contentOrNullSafe().orEmpty().take(80)
        publishPreview(
            ClipboardPreview.of(
                text = text,
                originDevice = origin.ifBlank { "电脑" },
                fromPc = true,
                nowMillis = System.currentTimeMillis(),
            ),
        )

        shelf.add(text, true)

        val expectedPeer = peer
        val applied = runCatching {
            mainHandler.post {
                if (!writeEnabled || peer != expectedPeer) return@post
                runCatching {
                    clipboardManager?.setPrimaryClip(ClipData.newPlainText("Hajimi 同步剪贴板", text))
                }
            }
        }.getOrDefault(false)
        if (applied) {
            lastAppliedDigest = incomingDigest
            lastAppliedAtMillis = now
            lastIncomingText = text
        }
        return applied
    }

    /**
     * 把 PC 最近推送的内容重新复制到本机剪贴板。
     * 不回传、不打印正文，仅返回给 UI 展示的长度提示。
     */
    @Synchronized
    fun copyLatestIncomingToClipboard(): Result<String> {
        if (!writeEnabled) return Result.failure(IllegalStateException("剪贴板同步已关闭"))
        val text = lastIncomingText
            ?: return Result.failure(IllegalStateException("电脑还没有推送过剪贴板内容"))
        val posted = runCatching {
            requireNotNull(clipboardManager).setPrimaryClip(ClipData.newPlainText("Hajimi 同步剪贴板", text))
        }.isSuccess
        return if (posted) {
            Result.success("已复制电脑内容（${text.length} 字）")
        } else {
            Result.failure(IllegalStateException("复制失败：系统剪贴板不可用"))
        }
    }

    /** 读取本机剪贴板文本；空白或超长时返回 null。 */
    fun readLocalClipboard(): String? {
        return runCatching {
            val clip = clipboardManager?.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            val text = clip.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            when {
                text.isBlank() -> null
                text.length > MAX_CLIPBOARD_CHARS -> null
                else -> text
            }
        }.getOrNull()
    }

    /** 构造发往 PC 的 module_event JSON。 */
    fun buildPushMessage(text: String, deviceLabel: String): String {
        val payload = ClipboardPayload(
            text = text,
            sentAt = System.currentTimeMillis(),
            originDevice = deviceLabel,
            hash = digestOf(text),
        )
        val envelope = buildEnvelope(payload, deviceLabel)
        return json.encodeToString(ModuleEventEnvelope.serializer(), envelope)
    }

    /** 本机推送成功后同步更新预览，首页快捷条立即反映最新一条跨端内容。 */
    @Synchronized
    fun recordLocalPush(text: String, deviceLabel: String) {
        if (!writeEnabled) return
        lastIncomingText = null
        shelf.add(text, false)
        lastAppliedDigest = digestOf(text)
        lastAppliedAtMillis = System.currentTimeMillis()
        publishPreview(
            ClipboardPreview.of(
                text = text,
                originDevice = deviceLabel,
                fromPc = false,
                nowMillis = System.currentTimeMillis(),
            ),
        )
    }

    private fun publishPreview(preview: ClipboardPreview) {
        previews.value = preview
        mainHandler.removeCallbacks(expirePreview)
        mainHandler.postDelayed(expirePreview, 10 * 60_000L)
        val callback = onPreviewChanged ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(preview)
        } else {
            mainHandler.post { runCatching { callback(preview) } }
        }
    }

    private fun buildEnvelope(payload: ClipboardPayload, deviceLabel: String): ModuleEventEnvelope {
        val payloadJson = json.encodeToJsonElement(ClipboardPayload.serializer(), payload).jsonObject
        return ModuleEventEnvelope(
            type = "module_event",
            module = "clipboard",
            action = "push",
            payload = payloadJson,
        )
    }

    private fun parseEnvelope(raw: String): ModuleEventEnvelope? {
        if (!raw.contains("module_event")) return null
        // 边界防护：完全不相关或异常超长的下行文本直接丢弃，不进入解析。
        if (raw.length > MAX_INCOMING_MESSAGE_CHARS) return null
        return runCatching {
            json.decodeFromString(ModuleEventEnvelope.serializer(), raw)
        }.getOrNull()
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? {
        return runCatching { this.content }.getOrNull()
    }

    companion object {
        const val MAX_CLIPBOARD_CHARS = 16_000
        private const val MAX_INCOMING_MESSAGE_CHARS = 64 * 1024
        private const val LOOP_GUARD_WINDOW_MS = 4_000L

        /** 稳定的内容摘要，仅用于去重，不可逆且不泄露原文。 */
        fun digestOf(text: String): String {
            val bytes = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            return bytes.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
