package app.inkpad.commands

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.ui.CheckRow
import app.inkpad.ui.ChoiceRow

/**
 * upstream's Shortcut dialog: a name (of a macro) and a key with Ctrl, Alt and Shift, pressed on a hardware keyboard or
 * chosen from a list. [conflict] names who else has the keys. [extra] adds buttons such as Reset and Delete.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShortcutDialog(
    title: String, name: String, nameEditable: Boolean, shortcut: Shortcut?, conflict: (Shortcut) -> String?,
    onDismiss: () -> Unit, extra: List<Pair<String, () -> Unit>> = emptyList(), onOk: (String, Shortcut?) -> Unit,
) {
    var newName by remember { mutableStateOf(name) }
    var key by remember { mutableStateOf(shortcut?.key.orEmpty()) }
    var ctrl by remember { mutableStateOf(shortcut?.let(ShortcutKeys::hasCtrl) ?: true) }
    var alt by remember { mutableStateOf(shortcut?.let(ShortcutKeys::hasAlt) ?: false) }
    var shift by remember { mutableStateOf(shortcut?.let(ShortcutKeys::hasShift) ?: false) }
    var capturing by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val current = if (key.isEmpty()) null else Shortcut(
        key.lowercase(),
        (if (ctrl) Shortcut.COMMAND else 0) or (if (alt) Shortcut.OPTION else 0) or (if (shift) Shortcut.SHIFT else 0),
    )
    val valid = ShortcutKeys.isValid(current)
    val other = current?.let(conflict)
    val none = stringResource(R.string.edit_shortcut_none)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (nameEditable) {
                    OutlinedTextField(
                        newName, { newName = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.edit_shortcut_name)) },
                    )
                } else {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                }
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .border(
                            if (capturing) 2.dp else 1.dp,
                            if (capturing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp),
                        )
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(10.dp))
                        .focusRequester(focus)
                        .onFocusChanged { capturing = it.isFocused }
                        .onPreviewKeyEvent { event ->
                            val native = event.nativeKeyEvent
                            val modified = native.isCtrlPressed || native.isAltPressed
                            // Plain Tab and Enter still move on and confirm.
                            val passes = !modified && (native.keyCode == AndroidKeyEvent.KEYCODE_TAB ||
                                native.keyCode == AndroidKeyEvent.KEYCODE_ENTER)
                            val pressed = ShortcutKeys.shortcut(native.keyCode, native.isCtrlPressed, native.isAltPressed, native.isShiftPressed)
                            if (pressed == null || passes) return@onPreviewKeyEvent false
                            if (native.action == AndroidKeyEvent.ACTION_DOWN) {
                                key = pressed.key
                                ctrl = native.isCtrlPressed
                                alt = native.isAltPressed
                                shift = native.isShiftPressed
                            }
                            true
                        }
                        .focusable()
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.edit_shortcut_capture)) { focus.requestFocus() }
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(current?.let(ShortcutKeys::describe) ?: none, style = MaterialTheme.typography.titleMedium)
                }
                Text(stringResource(R.string.edit_shortcut_hint), style = MaterialTheme.typography.bodySmall)
                FlowRow {
                    CheckRow(stringResource(R.string.edit_shortcut_ctrl), ctrl) { ctrl = it }
                    CheckRow(stringResource(R.string.edit_shortcut_alt), alt) { alt = it }
                    CheckRow(stringResource(R.string.edit_shortcut_shift), shift) { shift = it }
                }
                ChoiceRow(
                    stringResource(R.string.edit_shortcut_key), key, listOf("") + ShortcutKeys.choices,
                    { if (it.isEmpty()) none else ShortcutKeys.keyName(it) },
                ) { key = it }
                val warning = when {
                    current == null -> ""
                    other != null -> stringResource(R.string.edit_shortcut_conflict, ShortcutKeys.describe(current), other)
                    !valid -> stringResource(R.string.edit_shortcut_needs_modifier)
                    else -> stringResource(R.string.edit_shortcut_no_conflict)
                }
                if (warning.isNotEmpty()) {
                    Text(
                        warning, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
                        color = if (other != null || !valid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FlowRow {
                    TextButton({ key = "" }) { Text(stringResource(R.string.edit_shortcut_clear)) }
                    for ((label, run) in extra) TextButton(run) { Text(label) }
                }
            }
        },
        confirmButton = {
            TextButton({ onOk(newName.trim(), current) }, enabled = valid && (!nameEditable || newName.isNotBlank())) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
