package app.inkpad.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.inkpad.R

/** What the bar and the menu can ask for. */
interface EditorActions {
    fun new()
    fun open()
    fun save()
    fun saveAs()
}

@Composable
fun InkpadTheme(content: @Composable () -> Unit) {
    val colours = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF8AB4F8), surface = Color(0xFF1C1B1F))
    } else {
        lightColorScheme(primary = Color(0xFF1F5FBF), surface = Color(0xFFFFFFFF))
    }
    MaterialTheme(colorScheme = colours, content = content)
}

@Composable
fun EditorScreen(editor: EditorController, actions: EditorActions) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            EditorBar(editor, actions)
            Box(Modifier.fillMaxWidth().height(2.dp)) {
                if (editor.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider()
            }
            AndroidView(factory = { editor.view }, modifier = Modifier.fillMaxWidth().weight(1f))
            StatusBar(editor.status)
        }
    }
    editor.message?.let { MessageDialog(it, editor, actions) }
}

@Composable
private fun EditorBar(editor: EditorController, actions: EditorActions) {
    var menuShown by remember { mutableStateOf(false) }
    val ready = !editor.isBusy
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        val name = editor.name
        val spoken = stringResource(R.string.title_modified_spoken, name)
        Text(
            if (editor.isModified) stringResource(R.string.title_modified, name) else name,
            Modifier.weight(1f).padding(start = 16.dp, end = 8.dp).testTag("title")
                .semantics { if (editor.isModified) contentDescription = spoken },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        BarButton(R.drawable.ic_undo, R.string.undo, ready && editor.canUndo, editor::undo)
        BarButton(R.drawable.ic_redo, R.string.redo, ready && editor.canRedo, editor::redo)
        BarButton(R.drawable.ic_open, R.string.open, ready, actions::open)
        BarButton(R.drawable.ic_save, R.string.save, ready && (editor.isModified || editor.uri == null), actions::save)
        Box {
            BarButton(R.drawable.ic_more, R.string.more, ready) { menuShown = true }
            DropdownMenu(menuShown, onDismissRequest = { menuShown = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.new_document)) }, onClick = { menuShown = false; actions.new() })
                DropdownMenuItem(text = { Text(stringResource(R.string.save_as)) }, onClick = { menuShown = false; actions.saveAs() })
            }
        }
    }
}

@Composable
private fun BarButton(icon: Int, label: Int, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled) { Icon(painterResource(icon), stringResource(label)) }
}

/** The desktop's status bar; on a narrow phone it scrolls sideways instead of cutting its texts. */
@Composable
private fun StatusBar(status: StatusTexts) {
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 28.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusText(status.language, "language")
        StatusText(stringResource(R.string.status_position, status.line, status.column, status.position), "position")
        StatusText(stringResource(R.string.status_length, status.length, status.lines), "length")
        StatusText(status.lineEnding, "lineEnding")
        StatusText(status.encoding, "encoding")
        StatusText(stringResource(if (status.overtype) R.string.status_overtype else R.string.status_insert), "typing")
    }
}

@Composable
private fun StatusText(text: String, field: String) {
    Text(
        text, Modifier.testTag("status.$field"), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        maxLines = 1, softWrap = false,
    )
}

@Composable
private fun MessageDialog(message: Message, editor: EditorController, actions: EditorActions) {
    val close = { editor.message = null }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(message.title) },
        text = { Text(message.text) },
        confirmButton = {
            if (message.offersUtf8) {
                TextButton(onClick = {
                    close()
                    editor.convertToUtf8()
                    actions.save()
                }) { Text(stringResource(R.string.save_as_utf8)) }
            } else {
                TextButton(onClick = close) { Text(stringResource(R.string.ok)) }
            }
        },
        dismissButton = if (message.offersUtf8) ({ TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } }) else null,
    )
}

/** Asked before the text is replaced or the app is left with changes that are not saved. */
@Composable
fun UnsavedDialog(name: String, onSave: () -> Unit, onDiscard: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.unsaved_title)) },
        text = { Text(stringResource(R.string.unsaved_text, name)) },
        confirmButton = { TextButton(onClick = onSave) { Text(stringResource(R.string.save)) } },
        dismissButton = {
            Row {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = onDiscard) { Text(stringResource(R.string.dont_save)) }
            }
        },
    )
}
