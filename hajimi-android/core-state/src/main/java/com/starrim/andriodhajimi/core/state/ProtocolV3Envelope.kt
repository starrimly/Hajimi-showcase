package com.starrim.andriodhajimi.core.state

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Protocol v3 统一信封的模块域。 */
enum class ProtocolRealm(val wireName: String) {
    /** 哨塔与外勤算力域（PC/VPS/AI 监控与挂机钩子）。 */
    WATCH("watch"),

    /** 如蜜待办与个人助理域。 */
    MAJULA("majula"),

    /** 手机核心状态域。 */
    CORE("core"),
    ;

    companion object {
        /** 忽略首尾空白与大小写解析域名称，未知值返回 null。 */
        fun fromWireName(raw: String?): ProtocolRealm? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull {
                it.wireName == normalized || it.name.lowercase() == normalized
            }
        }
    }
}

/**
 * Protocol v3 统一模块与事件信封。
 *
 * 线上格式：
 * `{ "v": 3, "realm": "watch|majula|core", "action": "...", "payload": { ... }, "ts": 123 }`
 *
 * 解码同时兼容 v2 的 `module_event` 信封，并将其模块映射到对应 [ProtocolRealm]。
 * [payloadJson] 始终保存一个 JSON 对象的原始文本。
 */
data class ProtocolV3Envelope(
    val v: Int = 3,
    val realm: ProtocolRealm,
    val action: String,
    val payloadJson: String,
    val ts: Long,
) {
    /** 编码为符合 Protocol v3 规范的 JSON 字符串。 */
    fun encode(): String {
        val payload = parsePayloadObject(payloadJson)
        val root = buildJsonObject {
            put("v", v)
            put("realm", realm.wireName)
            put("action", action)
            put("payload", payload)
            put("ts", ts)
        }
        return root.toString()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * 容错解码。非法 JSON、未知 realm、未知 v2 module、缺失 action 均返回 null。
         * 未知字段被静默忽略，便于协议向前扩展。
         */
        fun decode(rawJson: String): ProtocolV3Envelope? {
            if (rawJson.isBlank()) return null
            val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
                ?: return null

            val type = root.stringOrNull("type")
            if (type == "module_event") return decodeV2ModuleEvent(root)

            val version = root.element("v")?.let { (it as? JsonPrimitive)?.intOrNull }
            val realmRaw = root.stringOrNull("realm")
            val isV3 = version == 3 || realmRaw != null
            if (!isV3) return null
            if (version != null && version != 3) return null

            val realm = ProtocolRealm.fromWireName(realmRaw) ?: return null
            val action = root.stringOrNull("action")?.takeIf { it.isNotBlank() } ?: return null
            val payload = parsePayloadObjectOrNull(root.element("payload")) ?: return null
            val ts = root.element("ts").asLongOrNull() ?: 0L
            return ProtocolV3Envelope(
                v = 3,
                realm = realm,
                action = action,
                payloadJson = payload.toString(),
                ts = ts,
            )
        }

        private fun decodeV2ModuleEvent(root: JsonObject): ProtocolV3Envelope? {
            val module = root.stringOrNull("module")?.trim()?.lowercase() ?: return null
            val realm = when (module) {
                "rumi" -> ProtocolRealm.MAJULA
                "clipboard", "core" -> ProtocolRealm.CORE
                "nodes", "quota", "watch", "kindle" -> ProtocolRealm.WATCH
                else -> return null
            }
            val action = root.stringOrNull("action")?.takeIf { it.isNotBlank() } ?: return null
            val payload = parsePayloadObjectOrNull(root.element("payload")) ?: return null
            val ts = root.element("ts").asLongOrNull()
                ?: payload.element("ts").asLongOrNull()
                ?: 0L
            return ProtocolV3Envelope(
                v = 3,
                realm = realm,
                action = action,
                payloadJson = payload.toString(),
                ts = ts,
            )
        }

        private fun parsePayloadObject(raw: String): JsonObject {
            val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            return parsed as? JsonObject ?: JsonObject(emptyMap())
        }

        private fun parsePayloadObjectOrNull(element: kotlinx.serialization.json.JsonElement?): JsonObject? {
            if (element == null) return JsonObject(emptyMap())
            return element as? JsonObject
        }

        private fun JsonObject.element(key: String): kotlinx.serialization.json.JsonElement? = this[key]

        private fun JsonObject.stringOrNull(key: String): String? {
            val primitive = this[key] as? JsonPrimitive ?: return null
            if (primitive.isString.not() && primitive.content == "null") return null
            return primitive.content
        }

        private fun kotlinx.serialization.json.JsonElement?.asLongOrNull(): Long? =
            (this as? JsonPrimitive)?.longOrNull
    }
}
