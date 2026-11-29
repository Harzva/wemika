package com.wangzan101.mika.wemika

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaTextField
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class WemikaMomentsRuntime(filesDir: File) {
    private val archive = WemikaMomentsArchive(filesDir)
    private val mutable = MutableStateFlow(Result())
    val state = mutable.asStateFlow()

    data class Result(val contact: String = "", val running: Boolean = false,
        val review: WemikaMomentsReview? = null, val error: String? = null)

    fun start(context: Context, contact: String, like: Boolean) {
        if (mutable.value.running) return
        val app = context.applicationContext as MikaApp
        if (ScreenAccessibility.instance.value == null) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val wechat = context.packageManager.getLaunchIntentForPackage(WECHAT_NOTIFICATION_PACKAGE)
        if (wechat == null || runCatching { context.startActivity(wechat) }.isFailure) {
            mutable.value = Result(contact, error = context.getString(R.string.wemika_moments_no_wechat))
            return
        }
        mutable.value = Result(contact, running = true)
        app.appScope.launch(Dispatchers.IO) {
            try {
                delay(850)
                val posts = captureWemikaMoments(app, contact, like)
                mutable.value = Result(contact, review = archive.save(contact, posts))
            } catch (e: CancellationException) {
                mutable.value = Result(contact)
                throw e
            } catch (e: Exception) {
                mutable.value = Result(contact, error = e.message ?: app.getString(R.string.wemika_crm_error))
            }
        }
    }

    suspend fun review(contact: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (!mutable.value.running) mutable.value = Result(contact, review = archive.review(contact))
    }
}

@Composable
internal fun WemikaMomentsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val runtime = app.wemika.moments
    val result by runtime.state.collectAsState()
    val access by ScreenAccessibility.instance.collectAsState()
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(result.contact) }
    val contact = name.trim()
    val hasContact = contact.isNotBlank() && !result.running

    MikaDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.wemika_moments_title)) },
        text = {
            Column(Modifier.heightIn(max = 395.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.wemika_moments_help))
                MikaTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.wemika_crm_contact_name)) }, singleLine = true)
                if (access == null) {
                    TextButton({ context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                        Text(stringResource(R.string.wemika_moments_grant))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton({ runtime.start(context, contact, false) }, enabled = hasContact && access != null) {
                        Text(stringResource(R.string.wemika_moments_collect))
                    }
                    TextButton({ scope.launch { runtime.review(contact) } }, enabled = hasContact) {
                        Text(stringResource(R.string.wemika_moments_review))
                    }
                }
                TextButton({ runtime.start(context, contact, true) }, enabled = hasContact && access != null) {
                    Text(stringResource(R.string.wemika_moments_like))
                }
                if (result.contact == contact) {
                    if (result.running) Text(stringResource(R.string.wemika_moments_running))
                    result.error?.let { Text(it) }
                    result.review?.let { review ->
                        Text(stringResource(R.string.wemika_moments_summary, review.posts.size, review.count7d, review.count30d, review.undated))
                        review.posts.forEach { post ->
                            Text(listOfNotNull(post.date, post.kind, post.title,
                                if (post.liked == true) stringResource(R.string.wemika_moments_liked) else null).joinToString(" · "))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text(stringResource(R.string.done)) } },
    )
}
