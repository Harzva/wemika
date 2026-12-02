package com.wangzan101.mika

import android.content.Context
import android.content.Intent
import com.wangzan101.mika.cap.sandbox.RootfsInstaller
import com.wangzan101.mika.cap.sandbox.RuntimePreparer
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.SkillsSync
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cap.wechat.WechatOwnerPort
import com.wangzan101.mika.core.cap.wemika.WemikaDomain
import com.wangzan101.mika.core.mcp.WemikaBridgePort
import com.wangzan101.mika.core.mcp.WemikaNodeMetadata
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.sandbox.SandboxService
import com.wangzan101.mika.ui.Route
import com.wangzan101.mika.voice.ondevice.OnDeviceSttBackend
import com.wangzan101.mika.voice.ondevice.SherpaOnnxBackend
import com.wangzan101.mika.wechat.AndroidWechatOwnerPort
import com.wangzan101.mika.wechat.WechatService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

object CurrentEdition : EditionSpec {
    override val isBotStudio: Boolean = false
    override val supportsWechat: Boolean = true
    override val supportsBundledSandbox: Boolean = true
    override val rootRoute: Route = Route.Chat
    override val defaultPersonalStart: Boolean = false
    override val onDeviceSttBackends: List<OnDeviceSttBackend> = listOf(SherpaOnnxBackend())

    override fun createRuntime(app: MikaApp): EditionRuntime = WechatEditionRuntime(app)
}

private class WechatEditionRuntime(private val app: MikaApp) : EditionRuntime {
    override fun onCreate(quit: Boolean) {
        app.wechat.ensureRunning()
        if (!quit) RuntimePreparer.ensure(app)
    }

    override fun resumeAfterQuit() {
        RuntimePreparer.ensure(app)
        app.wechat.ensureRunning()
    }

    override fun stopOnQuit() {
        runCatching { RuntimePreparer.stop(app) }
        runCatching { app.wechat.stop() }
        runCatching { app.stopService(Intent(app, WechatService::class.java)) }
        runCatching { app.stopService(Intent(app, SandboxService::class.java)) }
    }

    override fun prepareSandboxIfNeeded(context: Context, retryFailed: Boolean): Job? =
        RuntimePreparer.ensure(context, retryFailed = retryFailed)

    override suspend fun resetAndPrepareSandbox(context: Context) {
        RootfsInstaller.create(context).reset()
        RuntimePreparer.ensure(context, retryFailed = true)
    }

    override fun syncSkillsWhenReady(sandboxReady: suspend () -> Unit, isReady: () -> Boolean) {
        app.appScope.launch {
            sandboxReady()
            runCatching { SkillsSync.sync(SandboxDirs(app), proceed = isReady) }
        }
    }

    override fun onRemoteTaskEnded(task: RemoteTask, end: TaskState.Terminal) {
        app.wemika.onRemoteTaskEnded(task, end)
    }

    override fun wemikaBridgePort(packageName: String, metadata: () -> WemikaNodeMetadata): WemikaBridgePort =
        app.wemika.bridgePort(packageName, metadata)

    override fun wemikaDomainOrNull(): WemikaDomain = app.wemika.domain

    override fun channelFor(id: String): Channel? = app.wechat.channelFor(id)

    override fun canUnlockWechat(peer: ChannelPeer?): Boolean = app.wechat.store.canUnlock(peer)

    override fun wechatOwnerPort(app: MikaApp, runKey: String): WechatOwnerPort =
        AndroidWechatOwnerPort(app, runKey)

    override fun createPersonalSessionPort(app: MikaApp, local: PersonalSessionPort): PersonalSessionPort = local
}
