package app.inkpad.edit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.app.KeyValueStore
import app.inkpad.edit.ColumnEditorSettings.Format
import app.inkpad.edit.ColumnEditorSettings.Leading
import app.inkpad.edit.ColumnEditorSettings.Mode
import app.inkpad.ui.ChoiceRow

/** What the dialog holds: the three numbers as typed, in the format's base. */
class ColumnEditorForm(private val values: KeyValueStore) {
    var settings by mutableStateOf(ColumnEditorSettings.load(values))
        private set
    var initial by mutableStateOf(shown(settings.initial))
    var increase by mutableStateOf(shown(settings.increase))
    var repeat by mutableStateOf(shown(settings.repeatCount))

    private fun shown(number: Long) = ColumnEditor.format(number, settings.format)

    /** The first field that is not a number of the base; null when all are, or in text mode. */
    val invalid: String?
        get() = if (settings.mode == Mode.TEXT) null
        else listOf(initial, increase, repeat).firstOrNull { ColumnEditor.parse(it, settings.format.base) == null }

    val canApply: Boolean get() = invalid == null && (settings.mode == Mode.NUMBER || settings.text.isNotEmpty())

    fun change(new: ColumnEditorSettings) {
        settings = new
    }

    private fun read(): Boolean {
        val numbers = listOf(initial, increase, repeat).map { ColumnEditor.parse(it, settings.format.base) ?: return false }
        settings = settings.copy(initial = numbers[0], increase = numbers[1], repeatCount = numbers[2])
        return true
    }

    /** A new format rewrites the three numbers in the new base. */
    fun setFormat(format: Format) {
        if (!read()) return
        settings = settings.copy(format = format)
        initial = shown(settings.initial)
        increase = shown(settings.increase)
        repeat = shown(settings.repeatCount)
    }

    /** OK: the settings to apply, now saved; null when nothing can be done. */
    fun confirm(): ColumnEditorSettings? {
        if (!canApply) return null
        read()
        settings.save(values)
        return settings
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColumnEditorDialog(values: KeyValueStore, onClose: () -> Unit, onApply: (ColumnEditorSettings) -> Unit) {
    val form = remember { ColumnEditorForm(values) }
    val settings = form.settings
    val number = settings.mode == Mode.NUMBER
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.edit_column_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Option(stringResource(R.string.edit_column_text), !number) { form.change(settings.copy(mode = Mode.TEXT)) }
                Option(stringResource(R.string.edit_column_number), number) { form.change(settings.copy(mode = Mode.NUMBER)) }
                if (!number) {
                    OutlinedTextField(
                        settings.text, { form.change(settings.copy(text = it)) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.edit_column_text)) },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    )
                } else {
                    val hex = settings.format.base == 16
                    val keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (hex) KeyboardType.Ascii else KeyboardType.Number)
                    Field(R.string.edit_column_initial, form.initial, keyboard) { form.initial = it }
                    Field(R.string.edit_column_increase, form.increase, keyboard) { form.increase = it }
                    Field(R.string.edit_column_repeat, form.repeat, keyboard) { form.repeat = it }
                    form.invalid?.let { text ->
                        val rule = stringResource(
                            when (settings.format.base) {
                                16 -> R.string.edit_column_rule_hex
                                8 -> R.string.edit_column_rule_oct
                                2 -> R.string.edit_column_rule_bin
                                else -> R.string.edit_column_rule_dec
                            },
                        )
                        Text(
                            stringResource(R.string.edit_column_invalid, text, rule), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ChoiceRow(
                        stringResource(R.string.edit_column_leading), settings.leading, Leading.entries,
                        {
                            stringResource(
                                when (it) {
                                    Leading.NONE -> R.string.edit_column_leading_none
                                    Leading.ZEROS -> R.string.edit_column_leading_zeros
                                    Leading.SPACES -> R.string.edit_column_leading_spaces
                                },
                            )
                        },
                    ) { form.change(settings.copy(leading = it)) }
                    Text(stringResource(R.string.edit_column_format), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    FlowRow {
                        for ((label, format) in listOf(
                            R.string.edit_column_dec to Format.DEC, R.string.edit_column_hex to Format.HEX,
                            R.string.edit_column_oct to Format.OCT, R.string.edit_column_bin to Format.BIN,
                        )) {
                            val on = settings.format == format || (format == Format.HEX && settings.format == Format.HEX_UPPERCASE)
                            Option(stringResource(label), on, Modifier) { if (!on) form.setFormat(format) }
                        }
                    }
                    if (hex) {
                        ChoiceRow(
                            stringResource(R.string.edit_column_letters), settings.format, listOf(Format.HEX, Format.HEX_UPPERCASE),
                            { if (it == Format.HEX) "a-f" else "A-F" },
                        ) { form.setFormat(it) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({ form.confirm()?.let(onApply) }, enabled = form.canApply) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Field(label: Int, value: String, keyboard: KeyboardOptions, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(label)) }, keyboardOptions = keyboard,
    )
}

@Composable
private fun Option(text: String, isOn: Boolean, modifier: Modifier = Modifier.fillMaxWidth(), choose: () -> Unit) {
    Row(modifier.heightIn(min = 48.dp).selectable(isOn, role = Role.RadioButton, onClick = choose), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(isOn, onClick = null)
        Text(text, Modifier.padding(start = 8.dp, end = 16.dp))
    }
}
