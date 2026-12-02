package com.wangzan101.mika

import android.content.Context
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cap.wechat.WechatOwnerPort
import com.wangzan101.mika.core.cap.wemika.WemikaDomain
import com.wangzan101.mika.core.mcp.WemikaBridgePort
import com.wangzan101.mika.core.mcp.WemikaNodeMetadata
import com.wangzan101.mika.core.personal.PersonalSessionPort
import com.wangzan101.mika.core.remote.RemoteTask
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.ui.Route
import com.wangzan101.mika.voice.ondevice.OnDeviceSttBackend
import kotlinx.coroutines.Job

/**
 * Compile-time flavor descriptor (`src/wechat/` vs `src/botStudio/`) implemented by
 * `object CurrentEdition : EditionSpec`.
 */
interface EditionSpec {
    val isBotStudio: Boolean
    val supportsWechat: Boolean
    val supportsBundledSandbox: Boolean
    val rootRoute: Route
    val defaultPersonalStart: Boolean
    val onDeviceSttBackends: List<OnDeviceSttBackend>
    fun createRuntime(app: MikaApp): EditionRuntime
}

/**
 * Flavor-scoped runtime hooks wired by [MikaApp] and Android components so `botStudio`
 * avoids initializing or bundling `wechat`, `wemika`, or bundled Linux rootfs installers.
 */
interface EditionRuntime {
    fun onCreate(quit: Boolean)
    fun resumeAfterQuit()
    fun stopOnQuit()
    fun prepareSandboxIfNeeded(context: Context, retryFailed: Boolean = false): Job?
    suspend fun resetAndPrepareSandbox(context: Context)
    fun syncSkillsWhenReady(sandboxReady: suspend () -> Unit, isReady: () -> Boolean)
    fun onRemoteTaskEnded(task: RemoteTask, end: TaskState.Terminal)
    fun wemikaBridgePort(packageName: String, metadata: () -> WemikaNodeMetadata): WemikaBridgePort?
    fun wemikaDomainOrNull(): WemikaDomain?
    fun channelFor(id: String): Channel?
    fun canUnlockWechat(peer: ChannelPeer?): Boolean
    fun wechatOwnerPort(app: MikaApp, runKey: String): WechatOwnerPort?
    fun createPersonalSessionPort(app: MikaApp, local: PersonalSessionPort): PersonalSessionPort
}
