package app.inkpad.ui

import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.inkpad.R
import java.lang.ref.WeakReference

/** The parts every page and dialog of the app is made of, so that they look and behave alike. */

/** Takes the focus, and with it the keyboard, from the editor while a page covers it, and gives it back after the last page. */
private object PageFocus {
    private var pages = 0
    private var before = WeakReference<View>(null)

    fun enter(window: View) {
        if (pages++ == 0) before = WeakReference(window.findFocus())
    }

    fun leave(window: View) {
        pages--
        // Later: another page may take this one's place, or the closed page's command may choose the focus itself.
        window.post {
            val editor = before.get() ?: return@post
            if (pages == 0 && editor !== window && editor.isAttachedToWindow && (window.findFocus() ?: window) === window) editor.requestFocus()
        }
    }
}

/** A page over the whole window with a title and a way back; Back closes it too. The content scrolls. */
@Composable
fun Page(title: String, onClose: () -> Unit, actions: @Composable RowScope.() -> Unit = {}, scrolls: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onClose)
    val focus = remember { FocusRequester() }
    val window = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(Unit) {
        PageFocus.enter(window)
        keyboard?.hide()
        focus.requestFocus()
        onDispose { PageFocus.leave(window) }
    }
    Surface(Modifier.fillMaxSize().focusRequester(focus).focusable(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClose) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                Text(
                    title, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                actions()
            }
            HorizontalDivider()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                val column = Modifier.widthIn(max = 720.dp).fillMaxSize()
                Column(
                    if (scrolls) column.verticalScroll(rememberScrollState()).padding(16.dp) else column,
                    verticalArrangement = if (scrolls) Arrangement.spacedBy(16.dp) else Arrangement.Top, content = content,
                )
            }
        }
    }
}

/** A group of settings: radius 14, a thin border, 16 inside, as in the user's other Android apps. */
@Composable
fun SettingsCard(title: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
fun SwitchRow(text: String, isOn: Boolean, modifier: Modifier = Modifier, detail: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(isOn, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Switch(isOn, onCheckedChange = null, enabled = enabled)
    }
}

/** A check box whose text is part of the target. */
@Composable
fun CheckRow(text: String, isOn: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier.heightIn(min = 40.dp).toggleable(isOn, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(isOn, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** One of several values, picked from a menu. */
@Composable
fun <T> ChoiceRow(
    text: String, value: T, choices: List<T>, label: @Composable (T) -> String, modifier: Modifier = Modifier, enabled: Boolean = true,
    onChange: (T) -> Unit,
) {
    var shown by remember { mutableStateOf(false) }
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.DropdownList) { shown = true },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.bodyLarge)
        Box {
            Text(label(value), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyLarge)
            DropdownMenu(shown, onDismissRequest = { shown = false }) {
                choices.forEach { choice ->
                    DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                        shown = false
                        onChange(choice)
                    })
                }
            }
        }
    }
}

/** The main action of a card or page. */
@Composable
fun FilledAction(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(10.dp)) { Text(text) }
}

@Composable
fun OutlinedAction(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(10.dp)) { Text(text) }
}

/** An icon that only decorates the text next to it. */
@Composable
fun SmallIcon(icon: Int, modifier: Modifier = Modifier) = Icon(painterResource(icon), null, modifier.size(20.dp))
