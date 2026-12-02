package com.wangzan101.mika

import android.content.Context
import com.wangzan101.mika.botstudio.AndroidBiometricPromptDelegate
import com.wangzan101.mika.botstudio.BotStudioActivityTracker
import com.wangzan101.mika.botstudio.BotStudioSessionPort
import com.wangzan101.mika.botstudio.ReverseMcpBridge
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cap.wechat.WechatOwnerPort
import com.wangzan101.mika.core.cap.wemika.WemikaDomain
import com.wangzan101.mika.core.mcp.WemikaBridgePort
import com.wangzan101.mika.core.mcp.WemikaNodeMetadata
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.remote.RemoteEndpoints
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.RemoteRunExport
import com.wangzan101.mika.ui.Route
import com.wangzan101.mika.voice.ondevice.OnDeviceSttBackend
import kotlinx.coroutines.Job

object CurrentEdition : EditionSpec {
    override val isBotStudio: Boolean = true
    override val supportsWechat: Boolean = false
    override val supportsBundledSandbox: Boolean = false
    override val rootRoute: Route = Route.Personal
    override val defaultPersonalStart: Boolean = true
    override val onDeviceSttBackends: List<OnDeviceSttBackend> = emptyList()

    override fun createRuntime(app: MikaApp): EditionRuntime = BotStudioEditionRuntime(app)
}

internal class BotStudioEditionRuntime(
    private val app: MikaApp,
) : EditionRuntime {
    private val activityTracker by lazy { BotStudioActivityTracker(app) }
    @Volatile internal var activeSessionPort: BotStudioSessionPort? = null

    override fun onCreate(quit: Boolean) {
        activityTracker
    }

    override fun resumeAfterQuit() = Unit

    override fun stopOnQuit() = Unit

    override fun prepareSandboxIfNeeded(context: Context, retryFailed: Boolean): Job? = null

    override suspend fun resetAndPrepareSandbox(context: Context) = Unit

    override fun syncSkillsWhenReady(sandboxReady: suspend () -> Unit, isReady: () -> Boolean) = Unit

    override fun onRemoteTaskEnded(task: RemoteTask, end: TaskState.Terminal) {
        activeSessionPort?.notifyReverseMcpTaskEnded(task, end)
    }

    override fun wemikaBridgePort(packageName: String, metadata: () -> WemikaNodeMetadata): WemikaBridgePort? = null

    override fun wemikaDomainOrNull(): WemikaDomain? = null

    override fun channelFor(id: String): Channel? = null

    override fun canUnlockWechat(peer: ChannelPeer?): Boolean = false

    override fun wechatOwnerPort(app: MikaApp, runKey: String): WechatOwnerPort? = null

    override fun createPersonalSessionPort(app: MikaApp, local: PersonalSessionPort): PersonalSessionPort {
        val reverseEndpoints by lazy {
            val records = RemoteRunExport(app.remoteTasks) { RunStore(app) }
            RemoteEndpoints(
                tasks = app.remoteTasks,
                serverVersion = BuildConfig.VERSION_NAME,
                device = app.deviceAccess.access,
                history = null,
                records = records,
                calls = app.callPort,
                companion = app.remoteCompanion,
                paused = MikaPause.get(app),
                wemika = null,
            )
        }
        val biometricDelegate = AndroidBiometricPromptDelegate(
            activityProvider = { activityTracker.currentFragmentActivity() },
        )
        return BotStudioSessionPort(
            context = app,
            local = local,
            reverseMcpHandler = { req ->
                reverseEndpoints.handle(req, deviceAccess = true, historyAccess = false)
            },
            biometricDelegate = biometricDelegate,
            scope = app.appScope,
            onPhoneBotLocalStop = {
                runCatching {
                    val scoped = app.remoteTasks.scope(ReverseMcpBridge.REVERSE_MCP_OWNER)
                    scoped.list(50).forEach { task ->
                        if (task.state !is TaskState.Terminal) {
                            scoped.cancel(task.id)
                        }
                    }
                }
            },
        ).also { port ->
            activeSessionPort = port
            port.connectIfPaired()
        }
    }
}
