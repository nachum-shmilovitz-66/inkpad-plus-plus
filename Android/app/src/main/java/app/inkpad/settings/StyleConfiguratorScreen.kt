package app.inkpad.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.core.scintillaColour
import app.inkpad.ui.CheckRow
import app.inkpad.ui.ChoiceRow
import app.inkpad.ui.FilledAction

private val overrideTitles = listOf(
    R.string.settings_override_foreground, R.string.settings_override_background, R.string.settings_override_font,
    R.string.settings_override_size, R.string.settings_override_bold, R.string.settings_override_italic, R.string.settings_override_underline,
)

/**
 * upstream's Style Configurator under the editor, which stays in view and shows every change at once:
 * theme, language and style; colours, font, size and bold / italic / underline where the theme file has
 * them; extensions and user keywords; Global override.
 */
@Composable
fun StyleConfiguratorPanel(feature: SettingsFeature) {
    feature.configuratorRevision
    val model = feature.configurator
    val keyboard = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
    val height = (LocalConfiguration.current.screenHeightDp.dp - keyboard) * 0.6f
    HorizontalDivider()
    Surface(Modifier.fillMaxWidth().heightIn(max = height.coerceAtLeast(160.dp)), color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.settings_style_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, maxLines = 2,
                )
                TextButton({ model.cancel() }) { Text(stringResource(R.string.cancel)) }
                FilledAction(stringResource(R.string.settings_save_close), Modifier.padding(start = 4.dp)) { feature.saveStyles() }
            }
            HorizontalDivider()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) { Controls(feature, model) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(feature: SettingsFeature, model: StyleConfiguratorModel) {
    val c = model.controls
    val none = stringResource(R.string.settings_inherit)
    val global = stringResource(R.string.settings_global_styles)
    ChoiceRow(
        stringResource(R.string.settings_theme), model.themeName, model.themeNames, { feature.themeTitle(it) },
        onChange = feature::switchStyleTheme,
    )
    val languages = listOf("") + model.languages.map { it.first }
    ChoiceRow(
        stringResource(R.string.settings_language), model.language.orEmpty(), languages,
        { name -> model.languages.firstOrNull { it.first == name }?.second ?: global },
    ) { model.selectLanguage(it.ifEmpty { null }) }
    ChoiceRow(stringResource(R.string.settings_style), model.styleName.orEmpty(), model.styles, { it }) { model.selectStyle(it) }
    HorizontalDivider()

    // A text field keeps its own text while its style is shown; the model trims what it stores.
    val style = "${model.themeName}\n${model.language}\n${model.styleName}"

    ColourRow(stringResource(R.string.settings_foreground), c.foreground, style, model::setForeground)
    ColourRow(stringResource(R.string.settings_background), c.background, style, model::setBackground)
    val fonts = (StyleConfiguratorModel.FONT_NAMES + c.fontName).distinct()
    ChoiceRow(stringResource(R.string.settings_font_name), c.fontName, fonts, { it.ifEmpty { none } }, enabled = c.fontEnabled) {
        model.setFontName(it)
    }
    val sizes = (StyleConfiguratorModel.FONT_SIZES + c.fontSize).distinct().sortedBy { it.toIntOrNull() ?: 0 }
    ChoiceRow(stringResource(R.string.settings_font_size), c.fontSize, sizes, { it.ifEmpty { none } }, enabled = c.fontEnabled) {
        model.setFontSize(it)
    }
    FlowRow {
        CheckRow(stringResource(R.string.settings_bold), c.bold, enabled = c.fontEnabled) { model.setFontStyle(1, it) }
        CheckRow(stringResource(R.string.settings_italic), c.italic, enabled = c.fontEnabled) { model.setFontStyle(2, it) }
        CheckRow(stringResource(R.string.settings_underline), c.underline, enabled = c.fontEnabled) { model.setFontStyle(4, it) }
    }

    if (c.showsExtensions) {
        Heading(R.string.settings_extensions)
        Text(stringResource(R.string.settings_default_extensions, c.defaultExtensions), style = MaterialTheme.typography.bodySmall)
        var text by rememberSaveable(style) { mutableStateOf(c.userExtensions) }
        OutlinedTextField(
            text,
            {
                text = it
                model.setUserExtensions(it)
            },
            Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.settings_user_extensions)) }, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        )
    }
    if (c.showsKeywords) {
        Heading(R.string.settings_default_keywords)
        Box(Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
            SelectionContainer {
                Text(c.defaultKeywords, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
        var text by rememberSaveable(style) { mutableStateOf(c.userKeywords) }
        OutlinedTextField(
            text,
            {
                text = it
                model.setUserKeywords(it)
            },
            Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.settings_user_keywords)) }, minLines = 2, maxLines = 6,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        )
    }
    if (c.showsOverride) {
        Heading(R.string.settings_global_override)
        overrideTitles.forEachIndexed { index, title ->
            CheckRow(stringResource(title), c.override.flags[index]) { model.setOverride(index, it) }
        }
    }
}

@Composable
private fun Heading(title: Int) {
    Text(stringResource(title), Modifier.padding(top = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

/** A Scintilla colour (BGR) as Compose's. */
internal fun colourOf(bgr: Int): Color = Color(bgr and 0xFF, (bgr shr 8) and 0xFF, (bgr shr 16) and 0xFF)

/** A colour's swatch and value; tapping it opens the picker. Off when the style has no such colour. */
@Composable
private fun ColourRow(title: String, colour: Int?, style: String, onChange: (Int) -> Unit) {
    var picking by remember(style) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = colour != null, role = Role.Button) { picking = true },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val content = MaterialTheme.colorScheme.onSurface
        Text(title, Modifier.weight(1f), color = if (colour != null) content else content.copy(alpha = 0.38f))
        Text(
            colour?.let { "#" + StyleDocument.hex(it) } ?: stringResource(R.string.settings_inherit),
            Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
        )
        if (colour != null) Swatch(colour, Modifier.size(28.dp))
    }
    if (picking && colour != null) {
        ColourPicker(title, colour, onDismiss = { picking = false }) {
            picking = false
            onChange(it)
        }
    }
}

@Composable
private fun Swatch(colour: Int, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
        Box(Modifier.background(colourOf(colour)))
    }
}

/**
 * The picker's swatches, RRGGBB, five to a row so that they fit a narrow phone: greys, a light, a full
 * and a dark tone of red to blue, then purples and the rest.
 */
internal val palette: List<String> = listOf(
    "000000", "555555", "999999", "DDDDDD", "FFFFFF",
    "FF9999", "FFCC99", "FFF5B1", "B7E1A1", "A8D8F0",
    "E51400", "FF8000", "FFD700", "2EA043", "0969DA",
    "8B0000", "8B4513", "806600", "006400", "00008B",
    "D7BDE2", "8250DF", "4B0082", "FF00FF", "C3155A",
    "00FFFF", "008080", "2949C8", "6E7781", "E8E8E8",
)

/** A palette and a field for the value as upstream writes it, RRGGBB. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColourPicker(title: String, initial: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var hex by rememberSaveable { mutableStateOf(StyleDocument.hex(initial)) }
    val chosen = scintillaColour(hex)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(maxItemsInEachRow = 5) {
                    for (value in palette) {
                        val name = stringResource(R.string.settings_colour_value, value)
                        Box(
                            Modifier.size(48.dp).selectable(value == hex, role = Role.RadioButton) { hex = value }
                                .semantics { contentDescription = name },
                            contentAlignment = Alignment.Center,
                        ) {
                            Swatch(scintillaColour(value)!!, Modifier.size(if (value == hex) 44.dp else 32.dp))
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        hex, { typed -> hex = typed.removePrefix("#").uppercase().take(6) }, Modifier.weight(1f),
                        label = { Text(stringResource(R.string.settings_hex)) }, singleLine = true, isError = chosen == null,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                    )
                    if (chosen != null) Swatch(chosen, Modifier.padding(start = 12.dp).size(40.dp))
                }
            }
        },
        confirmButton = { TextButton({ chosen?.let(onPick) }, enabled = chosen != null) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
