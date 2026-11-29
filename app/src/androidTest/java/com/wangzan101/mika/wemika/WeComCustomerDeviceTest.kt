package com.wangzan101.mika.wemika

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.core.cap.wemika.MessageDirection
import com.wangzan101.mika.core.cap.wemika.WeComKfSupport
import com.wangzan101.mika.core.cap.wemika.WeComKfText
import com.wangzan101.mika.core.cap.wemika.WemikaClock
import com.wangzan101.mika.core.cap.wemika.WemikaDomain
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.Outbox
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.task.FileOutboxStore
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Local fixture with the official message shape and no WeCom credentials or network transport. */
@RunWith(AndroidJUnit4::class)
class WeComCustomerDeviceTest {
    @Test
    fun customerRepliesAndCrmSurviveReloadWithoutReplyingToManualQueue() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // The fixture owns its temporary CRM, delivery ledger, and mock transport.
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "wemika-wecom-test-").toFile()
        val outboxFile = File(directory, "outbox.json")
        val now = Instant.now()
        val first = fixture("wm-demo-a", "demo-a-1", "想了解婚礼摄影套餐", now)
        val second = fixture("wm-demo-b", "demo-b-1", "想咨询企业活动拍摄", now)
        val manual = fixture("wm-demo-c", "demo-c-1", "希望由人工确认订单", now)
        val sent = mutableListOf<Pair<ChannelPeer, Delivery.Result>>()
        val prompts = mutableListOf<List<String>>()
        val transport = object : Channel {
            override val id = WeComKfText.CHANNEL
            override val confirms = false
            override fun start(sink: ChannelInputSink) = AutoCloseable { }
            override suspend fun send(peer: ChannelPeer, delivery: Delivery): SendOutcome {
                sent += peer to (delivery as Delivery.Result)
                return SendOutcome.Delivered
            }
        }
        fun support(domain: WemikaDomain) = WeComKfSupport(
            domain = domain,
            outbox = Outbox(FileOutboxStore(outboxFile)),
            transport = transport,
            reply = { history ->
                prompts += history.map { it.text }
                "已接到您的咨询：${history.last().text}。可以再告诉我您计划的日期。"
            },
            clock = WemikaClock { now },
        )

        try {
            val service = support(WemikaRuntime(directory).domain)
            assertEquals(DeliveryState.Delivered, service.accept(first, autoReplyAllowed = true))
            assertEquals(DeliveryState.Delivered, service.accept(second, autoReplyAllowed = true))
            assertNull(service.accept(manual, autoReplyAllowed = false))

            val reopened = WemikaRuntime(directory).domain
            support(reopened).accept(first, autoReplyAllowed = true)
            val expectedPeers = listOf(first, second).map { request ->
                ChannelPeer(WeComKfText.CHANNEL, request.account.externalId, request.account.conversationId)
            }
            assertEquals(expectedPeers, sent.map { it.first })
            assertEquals(listOf(listOf(first.message.text), listOf(second.message.text)), prompts)
            assertEquals(2, FileOutboxStore(outboxFile).all().size)
            assertEquals(3, reopened.allContacts().size)
            listOf(first, second).forEachIndexed { index, request ->
                val contact = requireNotNull(reopened.resolveChannelContact(request.account))
                val history = reopened.channelHistory(request.account)
                assertEquals(listOf(MessageDirection.PEER, MessageDirection.SELF), history.map { it.direction })
                assertEquals(listOf(request.message.text, sent[index].second.text), history.map { it.text })
                val review = reopened.analyzeContact(contact.displayName)
                assertEquals(2, review.messageCount)
                assertEquals(15, review.dimensions15.size)
            }
            val manualHistory = reopened.channelHistory(manual.account)
            assertEquals(listOf(MessageDirection.PEER), manualHistory.map { it.direction })
            assertEquals(manual.message.text, manualHistory.single().text)
            Log.i("WeMikaWeComDemo", "simulated customers=3 auto_replies=2 crm_messages=5 dimensions=15 replay_sends=0")
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun fixture(customer: String, messageId: String, text: String, now: Instant): WeComKfText =
        checkNotNull(WeComKfText.parse(buildJsonObject {
            put("open_kfid", "wk-demo-desk")
            put("external_userid", customer)
            put("msgid", messageId)
            put("origin", 3)
            put("msgtype", "text")
            put("send_time", now.minusSeconds(1).epochSecond)
            putJsonObject("text") { put("content", text) }
        }, "wecom-demo-corp", "wk-demo-desk", now))
}
