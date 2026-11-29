package com.wangzan101.mika.wemika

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.cap.wemika.WemikaAnalysis
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaTextField
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WemikaCrmDialog(initialTarget: String = "", onClose: () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var name by rememberSaveable(initialTarget) { mutableStateOf(initialTarget) }
    var loading by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<CrmReview?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    val percent = remember { NumberFormat.getPercentInstance() }

    fun load(enroll: Boolean) {
        val target = name.trim()
        if (target.isEmpty() || loading) return
        keyboard?.hide()
        loading = true
        review = null
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val domain = app.wemika.domain
                    val contact = synchronized(domain) {
                        domain.resolvePerson(target) ?: if (enroll) domain.enrollContact(target) else null
                    } ?: return@runCatching null
                    CrmReview(domain.analyzeContact(contact.displayName), domain.monitorState(contact.displayName).pendingDraft?.replyText)
                }
            }
            review = result.getOrNull()
            error = when {
                result.isFailure -> R.string.wemika_crm_error
                review == null -> R.string.wemika_crm_missing
                else -> null
            }
            loading = false
        }
    }

    LaunchedEffect(initialTarget) { if (initialTarget.isNotBlank()) load(enroll = false) }

    MikaDialog(
        onDismissRequest = { if (!loading) onClose() },
        title = { Text(stringResource(R.string.wemika_crm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MikaTextField(
                    value = name,
                    onValueChange = { name = it.take(200); review = null; error = null },
                    modifier = Modifier.fillMaxWidth().testTag("wemika-crm-name"),
                    label = { Text(stringResource(R.string.wemika_crm_contact_name)) },
                    singleLine = true,
                    enabled = !loading,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val canLoad = name.isNotBlank() && !loading
                    TextButton(onClick = { load(true) }, enabled = canLoad, modifier = Modifier.testTag("wemika-crm-enroll")) {
                        Text(stringResource(R.string.add))
                    }
                    TextButton(onClick = { load(false) }, enabled = canLoad, modifier = Modifier.testTag("wemika-crm-analyze")) {
                        Text(stringResource(R.string.wemika_crm_analyze))
                    }
                }
                if (loading) Text(stringResource(R.string.wemika_crm_loading))
                error?.let { Text(stringResource(it)) }
                review?.let { current ->
                    val analysis = current.analysis
                    Column(
                        Modifier.heightIn(max = 235.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(analysis.displayName)
                        Text(stringResource(R.string.wemika_crm_summary, analysis.messageCount, analysis.dimensions15.size))
                        if (analysis.messageCount > 0) Text("${analysis.inferredStage.wireValue} · ${analysis.signalLevel}")
                        current.draft?.let { Text(stringResource(R.string.wemika_crm_draft, it)) }
                        analysis.dimensions15.forEach { metric ->
                            val value = if (metric.sampleSize > 0) percent.format(metric.normalized)
                                else stringResource(R.string.wemika_crm_no_sample)
                            Text(stringResource(R.string.wemika_crm_dimension, metric.label, value))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, enabled = !loading) { Text(stringResource(R.string.done)) } },
    )
}

private data class CrmReview(val analysis: WemikaAnalysis, val draft: String?)
