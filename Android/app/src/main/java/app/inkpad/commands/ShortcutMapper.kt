package app.inkpad.commands

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.app.Workbench
import app.inkpad.macro.MacroStore
import app.inkpad.ui.Page

/** Settings › Shortcut Mapper…: every command and saved macro with its hardware-keyboard shortcut. */
class ShortcutMapper(private val bench: Workbench, private val shortcuts: ShortcutStore, private val macros: MacroStore) {
    var isShown by mutableStateOf(false)
        private set
    var macrosPage by mutableStateOf(false)
    var filter by mutableStateOf("")
    var editing by mutableStateOf<ShortcutRow?>(null)

    fun show(macrosPage: Boolean) {
        this.macrosPage = macrosPage
        filter = ""
        editing = null
        isShown = true
    }

    fun close() {
        if (editing != null) editing = null else isShown = false
    }

    val rows: List<ShortcutRow>
        get() {
            val all = if (macrosPage) {
                ShortcutMapperModel.macroRows(macros.macros, bench.context.getString(R.string.edit_macro_menu))
            } else {
                ShortcutMapperModel.commandRows(bench.commands.all, shortcuts.overrides)
            }
            return ShortcutMapperModel.filter(all, filter)
        }

    fun conflict(shortcut: Shortcut, row: ShortcutRow): String? =
        ShortcutMapperModel.conflict(shortcut, row, bench.commands.all, shortcuts.overrides, macros.macros)

    /** A new shortcut (null clears it) and, for a macro, a new name. */
    fun apply(row: ShortcutRow, shortcut: Shortcut?, name: String = "") {
        val command = row.commandId
        val index = row.macroIndex
        if (command != null) {
            // Unchanged keys are not an override: a later default stays the user's.
            if (shortcut != row.shortcut) shortcuts[command] = shortcut ?: Shortcut.NONE
        } else if (index != null) {
            val macro = macros.macros.getOrNull(index) ?: return
            val changed = macro.copy(name = name.ifEmpty { macro.name }, key = shortcut?.key.orEmpty(), modifiers = shortcut?.modifiers ?: 0)
            saved(macros.replace(index, changed))
        }
    }

    fun reset(row: ShortcutRow) {
        row.commandId?.let(shortcuts::reset)
    }

    fun delete(row: ShortcutRow) {
        row.macroIndex?.let { saved(macros.remove(it)) }
    }

    private fun saved(ok: Boolean) {
        if (!ok) bench.showMessage(bench.context.getString(R.string.edit_macro_title), bench.context.getString(R.string.edit_macro_not_saved))
    }

    @Composable
    fun Content() {
        if (!isShown) return
        Page(stringResource(R.string.edit_shortcut_mapper), onClose = { isShown = false }, scrolls = false) {
            PrimaryTabRow(selectedTabIndex = if (macrosPage) 1 else 0) {
                Tab(!macrosPage, { macrosPage = false }, text = { Text(stringResource(R.string.edit_shortcut_main_menu)) })
                Tab(macrosPage, { macrosPage = true }, text = { Text(stringResource(R.string.edit_shortcut_macros)) })
            }
            OutlinedTextField(
                filter, { filter = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), singleLine = true,
                label = { Text(stringResource(R.string.edit_shortcut_filter)) },
            )
            val shown = rows
            if (shown.isEmpty()) Text(stringResource(R.string.edit_shortcut_empty), Modifier.padding(16.dp))
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.commandId ?: "macro ${it.macroIndex}" }) { row ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { editing = row }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(row.name, style = MaterialTheme.typography.bodyLarge)
                            Text(row.category, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(row.shortcutText, style = MaterialTheme.typography.bodyMedium)
                    }
                    HorizontalDivider()
                }
            }
        }
        editing?.let { row -> Edit(row) }
    }

    @Composable
    private fun Edit(row: ShortcutRow) {
        val isMacro = row.macroIndex != null
        val extra = if (isMacro) {
            stringResource(R.string.edit_shortcut_delete) to {
                delete(row)
                editing = null
            }
        } else {
            stringResource(R.string.edit_shortcut_reset) to {
                reset(row)
                editing = null
            }
        }
        ShortcutDialog(
            title = stringResource(if (isMacro) R.string.edit_shortcut_modify_macro else R.string.edit_shortcut_modify),
            name = row.name, nameEditable = isMacro, shortcut = row.shortcut, conflict = { conflict(it, row) },
            onDismiss = { editing = null }, extra = listOf(extra),
        ) { name, shortcut ->
            apply(row, shortcut, name)
            editing = null
        }
    }
}
