package com.wangzan101.mika.wemika

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.enterForeground
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Foreground polling loop for WeMika's enrolled WeChat contacts. */
class WemikaPollingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.wemika_polling_title), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (loop?.isActive == true) return START_NOT_STICKY
        if (!enterForeground(ID, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) { notification() }) {
            state.value = Status.Failed
            stopSelf()
            return START_NOT_STICKY
        }
        val app = application as MikaApp
        startedAtMs = System.currentTimeMillis()
        state.value = Status.Running
        WemikaNoticeListener.reconnect(app)
        loop = scope.launch {
            while (isActive && !FeatureFlags.get(app).quitRequested()) {
                if (!MikaPause.get(app).paused()) {
                    if (WemikaRuntime.supportsNativeScreen) app.wemika.pollOnce(app)
                    else WemikaNoticeListener.poll(app)
                }
                delay(POLL_INTERVAL_MS)
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        startedAtMs = Long.MAX_VALUE
        if (state.value != Status.Failed) state.value = Status.Stopped
        super.onDestroy()
    }

    private fun notification(): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.wemika_polling_title))
        .setContentText(getString(
            if (WemikaRuntime.supportsNativeScreen) R.string.wemika_polling_description
            else R.string.wemika_polling_notice_status,
        ))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    enum class Status { Stopped, Starting, Running, Failed }

    companion object {
        private const val CHANNEL = "wemika_polling"
        private const val ID = 42
        private const val POLL_INTERVAL_MS = 30_000L
        private val state = MutableStateFlow(Status.Stopped)
        @Volatile private var startedAtMs = Long.MAX_VALUE
        val status = state.asStateFlow()

        internal fun acceptsNotice(postedAtMs: Long): Boolean =
            state.value == Status.Running && postedAtMs >= startedAtMs

        fun start(context: Context) {
            if (state.value == Status.Running || state.value == Status.Starting) return
            if (FeatureFlags.get(context).quitRequested() || MikaPause.get(context).paused()) return
            state.value = Status.Starting
            runCatching {
                context.startForegroundService(Intent(context, WemikaPollingService::class.java))
            }.onFailure { state.value = Status.Failed }
        }

        fun stop(context: Context) {
            startedAtMs = Long.MAX_VALUE
            context.stopService(Intent(context, WemikaPollingService::class.java))
            val app = context.applicationContext as MikaApp
            app.taskState.run(WemikaRuntime.MONITOR_CONVERSATION)?.let { TaskService.cancel(app, it.key) }
        }
    }
}
