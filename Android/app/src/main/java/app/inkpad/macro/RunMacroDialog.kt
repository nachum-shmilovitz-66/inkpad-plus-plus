package app.inkpad.macro

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.ui.ChoiceRow

/**
 * upstream's Run a Macro Multiple Times. [onRun] gets the saved macro's number (null: the current recording) and the
 * count (null: until the end of the file).
 */
@Composable
fun RunMacroDialog(hasRecording: Boolean, saved: List<String>, onDismiss: () -> Unit, onRun: (Int?, Int?) -> Unit) {
    var choice by remember { mutableStateOf<Int?>(if (hasRecording || saved.isEmpty()) null else 0) }
    var untilEnd by remember { mutableStateOf(false) }
    var times by remember { mutableStateOf("1") }
    val current = stringResource(R.string.edit_macro_current)
    val count = times.toIntOrNull()?.takeIf { it in 1..9999 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_macro_run_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val choices: List<Int?> = (if (hasRecording) listOf(null) else emptyList()) + saved.indices.toList()
                ChoiceRow(stringResource(R.string.edit_macro_to_run), choice, choices, { it?.let(saved::getOrNull) ?: current }) { choice = it }
                Option(stringResource(R.string.edit_macro_run_times), !untilEnd) { untilEnd = false }
                OutlinedTextField(
                    times, { times = it }, Modifier.fillMaxWidth(), enabled = !untilEnd, singleLine = true, isError = !untilEnd && count == null,
                    label = { Text(stringResource(R.string.edit_macro_times)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Option(stringResource(R.string.edit_macro_until_end), untilEnd) { untilEnd = true }
            }
        },
        confirmButton = {
            TextButton({ onRun(choice, if (untilEnd) null else count) }, enabled = untilEnd || count != null) {
                Text(stringResource(R.string.edit_macro_run))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Option(text: String, isOn: Boolean, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(isOn, role = Role.RadioButton, onClick = choose),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(isOn, onClick = null)
        Text(text, Modifier.padding(start = 12.dp))
    }
}
