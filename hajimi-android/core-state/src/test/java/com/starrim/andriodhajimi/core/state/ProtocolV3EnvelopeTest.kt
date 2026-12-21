package com.starrim.andriodhajimi.core.state

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Protocol v3 统一信封编解码：v3 往返、v2 module_event 映射、非法输入与未知字段容错。
 */
class ProtocolV3EnvelopeTest {

    @Test
    fun decodesStandardV3EnvelopeAndIgnoresUnknownFields() {
        val raw = """
            {
              "v": 3,
              "realm": "majula",
              "action": "push",
              "payload": { "id": "abc", "nested": { "x": 1 } },
              "ts": 1796136900123,
              "future_field": { "anything": true }
            }
        """.trimIndent()

        val decoded = ProtocolV3Envelope.decode(raw)
        assertEquals(3, decoded?.v)
        assertEquals(ProtocolRealm.MAJULA, decoded?.realm)
        assertEquals("push", decoded?.action)
        assertEquals(1796136900123L, decoded?.ts)
        val payload = Json.parseToJsonElement(decoded!!.payloadJson).jsonObject
        assertEquals("abc", payload["id"]?.jsonPrimitive?.content)
        assertEquals(1, payload["nested"]?.jsonObject?.get("x")?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun encodesV3EnvelopeWithAllRequiredFields() {
        val envelope = ProtocolV3Envelope(
            realm = ProtocolRealm.WATCH,
            action = "sync",
            payloadJson = """{"accounts":[]}""",
            ts = 42L,
        )

        val root = Json.parseToJsonElement(envelope.encode()).jsonObject
        assertEquals("3", root["v"]?.jsonPrimitive?.content)
        assertEquals("watch", root["realm"]?.jsonPrimitive?.content)
        assertEquals("sync", root["action"]?.jsonPrimitive?.content)
        assertEquals("42", root["ts"]?.jsonPrimitive?.content)
        assertTrue(root["payload"] is kotlinx.serialization.json.JsonObject)
    }

    @Test
    fun encodeThenDecodeRoundTripsPayloadAndTimestamp() {
        val original = ProtocolV3Envelope(
            realm = ProtocolRealm.CORE,
            action = "ack",
            payloadJson = """{"ok":true,"items":[1,2,3]}""",
            ts = 1796136900999L,
        )

        val decoded = ProtocolV3Envelope.decode(original.encode())
        assertEquals(original.v, decoded?.v)
        assertEquals(original.realm, decoded?.realm)
        assertEquals(original.action, decoded?.action)
        assertEquals(original.ts, decoded?.ts)
        assertEquals(
            Json.parseToJsonElement(original.payloadJson),
            Json.parseToJsonElement(decoded!!.payloadJson),
        )
    }

    @Test
    fun mapsEveryV2ModuleEventToItsRealm() {
        val mapping = mapOf(
            "rumi" to ProtocolRealm.MAJULA,
            "clipboard" to ProtocolRealm.CORE,
            "core" to ProtocolRealm.CORE,
            "nodes" to ProtocolRealm.WATCH,
            "quota" to ProtocolRealm.WATCH,
            "watch" to ProtocolRealm.WATCH,
            "kindle" to ProtocolRealm.WATCH,
        )

        for ((module, realm) in mapping) {
            val raw = """
                {
                  "type": "module_event",
                  "module": "$module",
                  "action": "push",
                  "payload": { "module": "$module" },
                  "unknown": 1
                }
            """.trimIndent()
            val decoded = ProtocolV3Envelope.decode(raw)
            assertEquals("module=$module", realm, decoded?.realm)
            assertEquals("module=$module", 3, decoded?.v)
            assertEquals("push", decoded?.action)
            assertTrue(decoded!!.payloadJson.contains(module))
        }
    }

    @Test
    fun v2ModuleEventFallsBackToPayloadTimestamp() {
        val raw = """
            {
              "type": "module_event",
              "module": "clipboard",
              "action": "push",
              "payload": { "ts": 1796136900456 }
            }
        """.trimIndent()

        val decoded = ProtocolV3Envelope.decode(raw)
        assertEquals(1796136900456L, decoded?.ts)
        assertEquals(ProtocolRealm.CORE, decoded?.realm)
    }

    @Test
    fun unknownModuleOrRealmIsRejectedInsteadOfMisrouted() {
        assertNull(
            ProtocolV3Envelope.decode(
                """{"type":"module_event","module":"wormhole","action":"push","payload":{}}""",
            ),
        )
        assertNull(
            ProtocolV3Envelope.decode(
                """{"v":3,"realm":"elsewhere","action":"push","payload":{},"ts":1}""",
            ),
        )
    }

    @Test
    fun invalidJsonAndMalformedEnvelopesReturnNull() {
        assertNull(ProtocolV3Envelope.decode(""))
        assertNull(ProtocolV3Envelope.decode("   "))
        assertNull(ProtocolV3Envelope.decode("not-json"))
        assertNull(ProtocolV3Envelope.decode("[]"))
        assertNull(ProtocolV3Envelope.decode("""{"v":2,"realm":"core","action":"push","payload":{}}"""))
        assertNull(ProtocolV3Envelope.decode("""{"v":3,"realm":"core","action":"","payload":{}}"""))
        assertNull(ProtocolV3Envelope.decode("""{"v":3,"realm":"core","payload":{}}"""))
        assertNull(ProtocolV3Envelope.decode("""{"type":"module_event","action":"push","payload":{}}"""))
        assertNull(
            ProtocolV3Envelope.decode(
                """{"type":"module_event","module":"rumi","action":"push","payload":"not-object"}""",
            ),
        )
        assertNull(ProtocolV3Envelope.decode("""{"v":3,"realm":"core","action":"push","payload":[]}"""))
    }

    @Test
    fun missingPayloadDefaultsToEmptyObjectAndMissingTsDefaultsToZero() {
        val decoded = ProtocolV3Envelope.decode("""{"v":3,"realm":"core","action":"refresh"}""")

        assertEquals(ProtocolRealm.CORE, decoded?.realm)
        assertEquals("refresh", decoded?.action)
        assertEquals(0L, decoded?.ts)
        assertEquals("{}", decoded?.payloadJson)
    }

    @Test
    fun invalidPayloadTextStillProducesValidJsonEnvelope() {
        val envelope = ProtocolV3Envelope(
            realm = ProtocolRealm.MAJULA,
            action = "push",
            payloadJson = "not-a-json-object",
            ts = 7L,
        )

        val encoded = envelope.encode()
        assertFalse(encoded.contains("not-a-json-object"))
        val decoded = ProtocolV3Envelope.decode(encoded)
        assertEquals("{}", decoded?.payloadJson)
        assertEquals(7L, decoded?.ts)
    }

    @Test
    fun realmWireNamesAreStableAndTolerant() {
        assertEquals("watch", ProtocolRealm.WATCH.wireName)
        assertEquals("majula", ProtocolRealm.MAJULA.wireName)
        assertEquals("core", ProtocolRealm.CORE.wireName)
        assertEquals(ProtocolRealm.CORE, ProtocolRealm.fromWireName(" CORE "))
        assertEquals(ProtocolRealm.MAJULA, ProtocolRealm.fromWireName("Majula"))
        assertNull(ProtocolRealm.fromWireName(null))
        assertNull(ProtocolRealm.fromWireName(""))
        assertNull(ProtocolRealm.fromWireName("unknown"))
    }

    @Test
    fun decodedV3PayloadTextNeverContainsMiddleDot() {
        val decoded = ProtocolV3Envelope.decode(
            """{"v":3,"realm":"core","action":"push","payload":{"note":"ok"},"ts":1}""",
        )
        assertFalse(decoded!!.payloadJson.contains('\u00B7'))
    }
}
