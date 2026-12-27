package app.inkpad.feedback

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.ui.CheckRow
import app.inkpad.ui.FilledAction
import app.inkpad.ui.OutlinedAction
import app.inkpad.ui.Page
import app.inkpad.ui.SettingsCard
import app.inkpad.ui.SmallIcon
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FeedbackPage(model: FeedbackModel, onClose: () -> Unit, showLog: () -> Unit, mail: (FeedbackMail) -> Unit) {
    Page(stringResource(R.string.help_feedback_title), onClose) {
        SettingsCard {
            Text(stringResource(R.string.help_feedback_intro), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                model.message, model::write, Modifier.fillMaxWidth(), enabled = !model.isSending,
                label = { Text(stringResource(R.string.help_feedback_message)) }, minLines = 4, maxLines = 12,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
            Text(stringResource(R.string.help_feedback_impact), style = MaterialTheme.typography.bodyLarge)
            Impacts(model)
        }
        SettingsCard(stringResource(R.string.help_feedback_attachments)) { Attachments(model) }
        SettingsCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CheckRow(stringResource(R.string.help_feedback_logs), model.includesLogs, Modifier.weight(1f), !model.isSending, model::includeLogs)
                TextButton(showLog) { Text(stringResource(R.string.help_feedback_view_log)) }
            }
            model.picture?.let { Screenshot(model, it) }
            OutlinedTextField(
                model.contact, model::writeContact, Modifier.fillMaxWidth(), enabled = !model.isSending, singleLine = true,
                label = { Text(stringResource(R.string.help_feedback_contact)) },
                supportingText = { Text(stringResource(R.string.help_feedback_contact_hint)) },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Email),
            )
        }
        Hint(stringResource(R.string.help_feedback_how))
        Status(model, mail)
        FilledAction(stringResource(R.string.help_feedback_send), Modifier.fillMaxWidth(), model.canSend, model::send)
        if (model.waiting.isNotEmpty()) Waiting(model, mail)
    }
}

@Composable
private fun Hint(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

/** Read aloud when it changes. */
@Composable
private fun Spoken(text: String, color: Color) =
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun Impacts(model: FeedbackModel) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (impact in FeedbackImpact.entries) {
            val title = when (impact) {
                FeedbackImpact.BLOCKED -> R.string.help_impact_blocked
                FeedbackImpact.ANNOYING -> R.string.help_impact_annoying
                FeedbackImpact.IDEA -> R.string.help_impact_idea
            }
            FilterChip(model.impact == impact, { model.tap(impact) }, { Text(stringResource(title)) }, enabled = !model.isSending)
        }
    }
}

@Composable
private fun Screenshot(model: FeedbackModel, picture: WindowPicture) {
    val title = stringResource(R.string.help_feedback_screenshot)
    CheckRow(title, model.includesScreenshot, Modifier.fillMaxWidth(), !model.isSending, model::includeScreenshot)
    val image = picture.preview
    if (!model.includesScreenshot || image == null) return
    Hint(stringResource(R.string.help_feedback_screenshot_hint))
    Image(
        remember(image) { image.asImageBitmap() }, stringResource(R.string.help_feedback_screenshot_preview),
        Modifier.heightIn(max = 360.dp).border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)), contentScale = ContentScale.Fit,
    )
}

@Composable
private fun Attachments(model: FeedbackModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var noPicker by remember { mutableStateOf(false) }
    var nothingToPaste by remember { mutableStateOf(false) }
    fun attach(uris: List<Uri>) {
        nothingToPaste = false
        if (uris.isNotEmpty()) scope.launch { model.attach(withContext(Dispatchers.IO) { uris.map { pickedFile(context.contentResolver, it) } }) }
    }

    val images = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), ::attach)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::attach)
    fun pick(launch: () -> Unit) {
        noPicker = try {
            launch()
            false
        } catch (_: ActivityNotFoundException) {
            true
        }
    }

    for (item in model.attachments.items) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallIcon(if (item.isImage) R.drawable.ic_help_image else R.drawable.ic_help_file)
            Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(Feedback.sizeText(item.data.size.toLong()), style = MaterialTheme.typography.bodySmall)
            IconButton({ model.remove(item) }, enabled = !model.isSending) {
                Icon(painterResource(R.drawable.ic_help_remove), stringResource(R.string.help_feedback_remove, item.name))
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedAction(stringResource(R.string.help_feedback_add_images), enabled = !model.isSending) {
            pick { images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        }
        OutlinedAction(stringResource(R.string.help_feedback_add_files), enabled = !model.isSending) {
            pick { files.launch(arrayOf("text/*", "image/*", "application/json", "application/xml", "application/octet-stream")) }
        }
        OutlinedAction(stringResource(R.string.help_feedback_paste), enabled = !model.isSending) {
            scope.launch {
                val png = withContext(Dispatchers.IO) { pastedImage(context) }
                nothingToPaste = png == null
                if (png != null) model.paste(png)
            }
        }
    }
    val problem = when (val refusal = model.refusal) {
        is AttachmentRefusal.NotAllowed ->
            stringResource(R.string.help_feedback_not_allowed, refusal.name, FeedbackAttachments.TEXTS.joinToString(", ") { ".$it" })
        is AttachmentRefusal.TooBig -> stringResource(R.string.help_feedback_too_big, refusal.name, (FeedbackAttachments.MAX_BYTES shr 20).toInt())
        is AttachmentRefusal.Unreadable -> stringResource(R.string.help_feedback_unreadable, refusal.name)
        null -> stringResource(if (noPicker) R.string.error_no_picker else if (nothingToPaste) R.string.help_feedback_no_image else return)
    }
    Spoken(problem, MaterialTheme.colorScheme.error)
}

@Composable
private fun ColumnScope.Status(model: FeedbackModel, mail: (FeedbackMail) -> Unit) {
    val status = model.status
    if (status == FeedbackStatus.Idle) return
    val inView = remember { BringIntoViewRequester() }
    // With a picture ticked, the answer would come below the edge of the screen.
    LaunchedEffect(status) { inView.bringIntoView() }
    Column(Modifier.bringIntoViewRequester(inView), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (status) {
            FeedbackStatus.Idle -> Unit
            FeedbackStatus.Packing -> Working(stringResource(R.string.help_feedback_packing), model.seconds)
            is FeedbackStatus.Uploading -> Working(stringResource(R.string.help_feedback_uploading, Feedback.sizeText(status.bytes)), model.seconds)
            is FeedbackStatus.Done -> {
                val outcome = status.outcome
                val good = outcome == FeedbackOutcome.Sent || outcome is FeedbackOutcome.Kept
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val icon = when {
                        outcome == FeedbackOutcome.Sent -> R.drawable.ic_help_done
                        good -> R.drawable.ic_help_clock
                        else -> R.drawable.ic_help_warning
                    }
                    val color = if (good) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    Icon(painterResource(icon), null, Modifier.size(24.dp), color)
                    Spoken(outcomeText(outcome), color)
                }
                outcome.mail?.let { zip -> OutlinedAction(stringResource(R.string.help_feedback_email_instead)) { mail(zip) } }
            }
        }
    }
}

@Composable
private fun Working(text: String, seconds: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp))
        Column {
            Spoken(text, MaterialTheme.colorScheme.onSurface)
            Hint(stringResource(R.string.help_feedback_seconds, seconds))
        }
    }
}

@Composable
private fun outcomeText(outcome: FeedbackOutcome): String = when (outcome) {
    FeedbackOutcome.Sent -> stringResource(R.string.help_feedback_sent)
    is FeedbackOutcome.Kept -> stringResource(R.string.help_feedback_kept)
    is FeedbackOutcome.Refused -> stringResource(R.string.help_feedback_refused, outcome.reason)
    is FeedbackOutcome.TooBig -> stringResource(R.string.help_feedback_zip_too_big, (FeedbackService.MAX_ZIP_BYTES shr 20).toInt())
    is FeedbackOutcome.NotKept -> if (outcome.full) {
        stringResource(R.string.help_feedback_full, FeedbackOutbox.MAX_ITEMS, (FeedbackOutbox.MAX_BYTES shr 20).toInt())
    } else {
        stringResource(R.string.help_feedback_not_kept)
    }
    FeedbackOutcome.Failed -> stringResource(R.string.help_feedback_failed)
}

@Composable
private fun Waiting(model: FeedbackModel, mail: (FeedbackMail) -> Unit) {
    val scope = rememberCoroutineScope()
    SettingsCard(stringResource(R.string.help_waiting_title)) {
        model.waiting.forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider()
            Text(item.preview.ifEmpty { stringResource(R.string.help_waiting_no_text) }, style = MaterialTheme.typography.bodyLarge)
            Hint(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(item.written)))
            val problem = when (item.stopped) {
                StopReason.REFUSED -> stringResource(R.string.help_waiting_refused, item.reason)
                StopReason.TOO_MANY_TRIES -> stringResource(R.string.help_waiting_tries, FeedbackOutbox.MAX_SERVER_TRIES)
                StopReason.EXPIRED -> stringResource(R.string.help_waiting_expired, (FeedbackOutbox.MAX_AGE / (24 * 3600_000)).toInt())
                null -> null
            }
            if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            FlowRow {
                TextButton({ model.sendNow(item.id) }, enabled = model.trying == null) {
                    Text(stringResource(if (model.trying == item.id) R.string.help_waiting_sending else R.string.help_waiting_send_now))
                }
                TextButton({ scope.launch { model.mailOf(item.id)?.let(mail) } }) { Text(stringResource(R.string.help_waiting_email)) }
                TextButton({ model.delete(item.id) }) { Text(stringResource(R.string.help_waiting_delete), color = MaterialTheme.colorScheme.error) }
            }
        }
        Hint(stringResource(R.string.help_waiting_hint))
    }
}

/** The end of the newest log, as it would be sent. */
@Composable
fun LogPage(directory: File, io: CoroutineDispatcher, onClose: () -> Unit) {
    val lines by produceState<List<String>?>(null) { value = withContext(io) { newestLines(directory) } }
    Page(stringResource(R.string.help_log_title), onClose, scrolls = false) {
        val shown = lines ?: return@Page
        if (shown.isEmpty()) Text(stringResource(R.string.help_log_empty), Modifier.padding(16.dp))
        LazyColumn(Modifier.padding(horizontal = 16.dp)) {
            items(shown) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private const val MOST_SHOWN = 256 * 1024

private fun newestLines(directory: File): List<String> = try {
    LogFolder.logs(directory).lastOrNull()?.let { log ->
        RandomAccessFile(log, "r").use { file ->
            val start = maxOf(0, file.length() - MOST_SHOWN)
            file.seek(start)
            val bytes = ByteArray((file.length() - start).toInt())
            file.readFully(bytes)
            // Newest first; a first line that was cut is left out.
            String(bytes, Charsets.UTF_8).lines().filter { it.isNotEmpty() }.drop(if (start > 0) 1 else 0).reversed()
        }
    }.orEmpty()
} catch (_: IOException) {
    emptyList()
}

private fun pickedFile(resolver: ContentResolver, uri: Uri): PickedFile {
    var name: String? = null
    var size: Long? = null
    try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
            if (row.moveToFirst()) {
                name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(row::getString)
                size = row.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getLong)
            }
        }
    } catch (_: RuntimeException) {
        // The other app failed; reading it below tells the user.
    }
    return PickedFile(FeedbackAttachments.nameFor(name, resolver.getType(uri)), size) {
        resolver.openInputStream(uri) ?: throw FileNotFoundException("nothing handed over")
    }
}

private const val MOST_PIXELS = 4096

/** The clipboard's image as a PNG, or null when it has none. */
private fun pastedImage(context: Context): ByteArray? {
    val clip = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return null
    val uri = (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it).uri } ?: return null
    return imageAt(uri, context.contentResolver)
}

internal fun imageAt(uri: Uri, resolver: ContentResolver): ByteArray? {
    // Only what another app lends: a file: address could name Inkpad's own files.
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || resolver.getType(uri)?.startsWith("image/") != true) return null
    return try {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MOST_PIXELS) decoder.setTargetSampleSize((longest + MOST_PIXELS - 1) / MOST_PIXELS)
        }
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) { // the other app's own fault can be any of them
        null
    }
}
