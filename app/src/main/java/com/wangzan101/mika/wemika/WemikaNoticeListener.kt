package com.wangzan101.mika.wemika

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.proactive.NoticeDecision
import com.wangzan101.mika.core.proactive.NoticeFilter
import com.wangzan101.mika.core.proactive.NoticeShapes
import com.wangzan101.mika.proactive.NoticeMapper
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dedicated system permission and event path for the WeMika monitor. */
class WemikaNoticeListener : NotificationListenerService() {
    private val app get() = application as MikaApp

    override fun onListenerConnected() {
        listener = this
    }

    override fun onListenerDisconnected() {
        if (listener === this) listener = null
    }

    override fun onDestroy() {
        if (listener === this) listener = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName != WECHAT_NOTIFICATION_PACKAGE || !WemikaPollingService.acceptsNotice(sbn.postTime)) return
        app.appScope.launch(worker) { receive(sbn, MonitorSource.Notification) }
    }

    private fun receive(sbn: StatusBarNotification, source: MonitorSource) {
        if (!readable(app) || !eligible(sbn)) return
        val record = NoticeMapper.read(sbn)?.toRecord()?.let { NoticeShapes.apply(NoticeFilter.sanitize(it)) } ?: return
        if (NoticeFilter.decide(record, wechat, app.appAccess.current().blocked) != NoticeDecision.Keep) return
        app.wemika.onWeChatNotification(app, record, source)
    }

    companion object {
        private val wechat = setOf(WECHAT_NOTIFICATION_PACKAGE)
        private val worker = Dispatchers.IO.limitedParallelism(1)
        @Volatile private var listener: WemikaNoticeListener? = null

        private fun component(context: Context) = ComponentName(context, WemikaNoticeListener::class.java)

        /** Makes the listener visible in Android's permission page. Only call after a user action. */
        internal fun prepare(context: Context): Boolean = runCatching {
            val pm = context.packageManager
            val name = component(context)
            if (pm.getComponentEnabledSetting(name) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(name, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            }
        }.isSuccess

        internal fun authorized(context: Context): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component(context))
        }.getOrDefault(false)

        internal fun reconnect(context: Context) {
            if (listener == null && authorized(context)) {
                runCatching { NotificationListenerService.requestRebind(component(context)) }
            }
        }

        internal suspend fun poll(app: MikaApp) = withContext(worker) {
            if (!readable(app)) return@withContext
            val current = listener
            val active = current?.let { runCatching { it.activeNotifications }.getOrNull() }
            if (current == null || active == null) {
                WemikaMonitorDiagnostics.report(MonitorSource.Poll, MonitorOutcome.ListenerUnavailable)
                return@withContext
            }
            // Keep the latest 30, processing oldest first so the most recent draft wins.
            val notices = active.asSequence().filter(::eligible)
                .sortedByDescending { it.postTime }.take(30).toList()
            if (notices.isEmpty()) WemikaMonitorDiagnostics.report(MonitorSource.Poll, MonitorOutcome.NoNotice)
            notices.asReversed().forEach { current.receive(it, MonitorSource.Poll) }
        }

        private fun eligible(sbn: StatusBarNotification): Boolean =
            sbn.packageName == WECHAT_NOTIFICATION_PACKAGE &&
                WemikaPollingService.acceptsNotice(sbn.postTime) &&
                sbn.notification.visibility != Notification.VISIBILITY_SECRET

        private fun readable(app: MikaApp): Boolean {
            if (WemikaPollingService.status.value != WemikaPollingService.Status.Running ||
                FeatureFlags.get(app).quitRequested() || MikaPause.get(app).paused() ||
                !app.getSystemService(PowerManager::class.java).isInteractive ||
                app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
            val access = app.appAccess.current()
            return access.available && WECHAT_NOTIFICATION_PACKAGE !in access.blocked
        }
    }
}
