package com.wangzan101.mika.wemika

import android.app.Notification
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.DeviceSupport.pollUntil
import com.wangzan101.mika.core.proactive.NoticeDecision
import com.wangzan101.mika.core.proactive.NoticeFilter
import com.wangzan101.mika.core.proactive.NoticeRecord
import com.wangzan101.mika.core.proactive.NoticeShapes
import com.wangzan101.mika.proactive.NoticeMapper
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29, maxSdkVersion = 30)
class WemikaNotificationDeviceTest {
    @Test
    fun notificationAndPollObservationsCreateOneLocalCrmDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MikaApp
        assumeTrue("Run with -PdevInstall for a separate application and CRM", app.packageName.endsWith(".dev"))
        assumeTrue("Dev app must have no notification access", !WemikaNoticeListener.authorized(app))
        assertEquals(WemikaPollingService.Status.Stopped, WemikaPollingService.status.value)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "wemika-notice-test-").toFile()
        val name = "测试客户"
        val body = "请问能发一份报价吗？"
        try {
            val runtime = WemikaRuntime(directory)
            runtime.domain.enrollContact(name)
            // API 29–30 can start the foreground monitor without launching an activity.
            instrumentation.runOnMainSync { WemikaPollingService.start(app) }
            assertNotNull("Dev monitor did not start", pollUntil(10_000) {
                WemikaPollingService.status.value.takeIf { it == WemikaPollingService.Status.Running }
            })
            val now = System.currentTimeMillis()
            val notice = fixture(app, name, "[3条]$name: $body", now)
            val callbackRecord = record(notice)
            assertEquals(false, callbackRecord.group)
            assertEquals(now, callbackRecord.postedAtMs)
            assertTrue("Keep the device unlocked and interactive", runtime.onWeChatNotification(
                app, callbackRecord, MonitorSource.Notification,
            ))
            assertFalse(runtime.onWeChatNotification(app, record(notice.clone()), MonitorSource.Poll))
            val group = record(fixture(app, name, "群成员: $body", now + 1))
            assertEquals(true, group.group)
            assertFalse(runtime.onWeChatNotification(app, group, MonitorSource.Notification))

            val persisted = WemikaRuntime(directory).domain
            val review = persisted.analyzeContact(name)
            assertEquals(1, review.messageCount)
            assertEquals(15, review.dimensions15.size)
            val draft = requireNotNull(persisted.monitorState(name).pendingDraft)
            assertEquals(body, draft.incomingText)
            assertTrue(draft.replyText.isNotBlank())
        } finally {
            instrumentation.runOnMainSync { WemikaPollingService.stop(app) }
            directory.deleteRecursively()
        }
    }

    private fun record(notice: StatusBarNotification): NoticeRecord {
        val raw = requireNotNull(NoticeMapper.read(notice)).toRecord()
        val record = NoticeShapes.apply(NoticeFilter.sanitize(raw))
        assertEquals(NoticeDecision.Keep, NoticeFilter.decide(record, setOf(WECHAT_NOTIFICATION_PACKAGE), emptySet()))
        return record
    }

    /** In-memory framework data. This never registers a channel or posts a system notification. */
    @Suppress("DEPRECATION")
    private fun fixture(context: Context, title: String, text: String, time: Long): StatusBarNotification {
        val notification = Notification.Builder(context, "wemika-test-fixture")
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        return StatusBarNotification(
            WECHAT_NOTIFICATION_PACKAGE, WECHAT_NOTIFICATION_PACKAGE, 70, "wemika-test-fixture",
            Process.myUid(), Process.myPid(), 0, notification, Process.myUserHandle(), time,
        )
    }
}
