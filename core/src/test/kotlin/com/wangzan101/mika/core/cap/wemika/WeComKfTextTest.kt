package com.wangzan101.mika.core.cap.wemika

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WeComKfTextTest {
    private val now = Instant.parse("2026-11-29T05:00:00Z")
    private val payload = buildJsonObject {
        put("origin", 3)
        put("msgtype", "text")
        put("open_kfid", "wk-fixture")
        put("external_userid", "wm-customer-1")
        put("msgid", "m-fixture")
        put("send_time", now.minusSeconds(30).epochSecond)
        putJsonObject("text") { put("content", "想了解婚礼摄影服务") }
    }

    @Test
    fun mapsCustomerTextWithStablePseudonymousIdentityAndTime() {
        val parsed = checkNotNull(parse())
        assertEquals(parsed, parse())
        assertEquals("wecom-kf", parsed.account.channel)
        assertFalse(parsed.account.displayName.contains("wm-customer-1"))
        assertFalse(parsed.account.externalId.contains("wm-customer-1"))
        assertEquals(parsed.account.displayName, parsed.message.target)
        assertEquals(parsed.account.conversationId, parsed.message.conversationId)
        assertEquals(MessageDirection.PEER, parsed.message.direction)
        assertEquals("想了解婚礼摄影服务", parsed.message.text)
        assertEquals(now.minusSeconds(30), parsed.message.occurredAt)
    }

    @Test
    fun isolatesCustomersAndTenantsAndDistinguishesIdenticalTextsByServerId() {
        val first = checkNotNull(parse())
        val anotherCustomer = checkNotNull(parse(payload.replaced("external_userid", "wm-customer-2")))
        val anotherTenant = checkNotNull(WeComKfText.parse(payload, "another-corp", "wk-fixture", now))
        val anotherDesk = checkNotNull(WeComKfText.parse(payload.replaced("open_kfid", "wk-second"), "corp-demo", "wk-second", now))
        val anotherMessage = checkNotNull(parse(payload.replaced("msgid", "m-next")))

        assertNotEquals(first.account, anotherCustomer.account)
        assertNotEquals(first.account, anotherTenant.account)
        assertNotEquals(first.account, anotherDesk.account)
        assertNotEquals(first.message.idempotencyKey, anotherCustomer.message.idempotencyKey)
        assertEquals(first.account, anotherMessage.account)
        assertNotEquals(first.message.idempotencyKey, anotherMessage.message.idempotencyKey)
        assertNotEquals(first.message.signature, anotherMessage.message.signature)
    }

    @Test
    fun rejectsWrongDeskAndNonCustomerOrMalformedMessages() {
        listOf(
            payload.replaced("open_kfid", "wk-unconfigured"),
            JsonObject(payload + ("origin" to JsonPrimitive(5))),
            payload.replaced("origin", "3"),
            payload.replaced("msgtype", "event"),
            payload.replaced("external_userid", " "),
            JsonObject(payload - "msgid"),
            payload.replaced("text", "unexpected shape"),
            JsonObject(payload + ("text" to buildJsonObject { put("content", " ") })),
            JsonObject(payload + ("send_time" to JsonPrimitive(0))),
            JsonObject(payload + ("send_time" to JsonPrimitive(now.toEpochMilli()))),
        ).forEach { assertNull(parse(it)) }
        assertNull(WeComKfText.parse(payload, " ", "wk-fixture", now))
    }

    private fun parse(event: JsonObject = payload) = WeComKfText.parse(event, "corp-demo", "wk-fixture", now)

    private fun JsonObject.replaced(key: String, value: String) = JsonObject(this + (key to JsonPrimitive(value)))
}
