package com.starrim.andriodhajimi.core.state

import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Keep only hashes of the last successful joint snapshot. No remote deletes. */
object ProfileMerge {
    class Plan(val result: String, val baseline: String, val conflicts: Int, val ticket: String,
               val pcChanged: Boolean, val phoneChanged: Boolean)

    private fun digest(s: String) = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

    private fun hash(row: JsonObject) = digest(JsonObject(row.toSortedMap()).toString())

    fun plan(phone: String, pc: String, previous: String, ticket: String? = null, preferPhone: Boolean = false): Plan {
        val left = Json.parseToJsonElement(phone).jsonObject
        val right = Json.parseToJsonElement(pc).jsonObject
        val base = Json.parseToJsonElement(previous).jsonObject
        val combined = mutableMapOf<String, JsonElement>()
        val next = mutableMapOf<String, JsonElement>()
        var conflicts = 0
        var pcChanged = false
        var phoneChanged = false
        val fingerprint = digest(phone + "\n" + pc)
        for (section in listOf("quotas", "nodes")) {
            fun rows(root: JsonObject): Map<String, JsonObject> {
                val list = root.getValue(section).jsonArray
                val entries = list.map { it.jsonObject }.associateBy { it.getValue("id").jsonPrimitive.content }
                require(entries.size == list.size && entries.keys.all { it.isNotBlank() })
                return entries
            }
            val local = rows(left)
            val remote = rows(right)
            val result = mutableListOf<JsonObject>()
            fun empty(row: JsonObject) = section == "quotas" && row.getValue("key").jsonPrimitive.content.isBlank()
            for (id in remote.keys + local.keys) {
                val key = "$section:$id"
                val a = local[id]
                val b = remote[id]
                val old = base[key]?.jsonPrimitive?.content
                val chosen = when {
                    a == null -> requireNotNull(b)
                    b == null || a == b -> a
                    old == null && empty(b) && !empty(a) -> a
                    old == null && empty(a) && !empty(b) -> b
                    old == hash(a) -> b
                    old == hash(b) -> a
                    else -> {
                        if (fingerprint != ticket) conflicts++
                        if (preferPhone) a else b
                    }
                }
                if (chosen != a && !(a == null && empty(chosen))) phoneChanged = true
                if (chosen != b) pcChanged = true
                result.add(chosen)
                next[key] = JsonPrimitive(hash(chosen))
            }
            require(result.size <= 64)
            combined[section] = JsonArray(result)
        }
        return Plan(JsonObject(combined).toString(), JsonObject(next).toString(), conflicts,
            fingerprint, pcChanged, phoneChanged)
    }
}
