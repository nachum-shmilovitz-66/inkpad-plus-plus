package app.inkpad.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.SubmenuEntry

/** A menu to show: its title and what is in it. */
class Menu(val title: String?, val entries: () -> List<MenuEntry>)

/** Menus read the same on every screen: a sheet from the bottom on a phone, a drop-down on a wide window. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuSheet(menu: Menu, commands: CommandRegistry, describe: (String) -> String?, onClose: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        MenuList(menu, commands, describe, onClose, Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp))
    }
}

@Composable
fun MenuDropDown(menu: Menu, commands: CommandRegistry, describe: (String) -> String?, onClose: () -> Unit) {
    DropdownMenu(true, onDismissRequest = onClose, scrollState = rememberScrollState()) {
        MenuList(menu, commands, describe, onClose, Modifier.widthIn(min = 260.dp, max = 420.dp), scrolls = false)
    }
}

/** The entries one under the other; a submenu opens in place of the list, with a way back. */
@Composable
private fun MenuList(
    menu: Menu, commands: CommandRegistry, describe: (String) -> String?, onClose: () -> Unit, modifier: Modifier, scrolls: Boolean = true,
) {
    var path by remember(menu) { mutableStateOf(listOf(menu)) }
    val shown = path.last()
    val entries = remember(shown) { shown.entries() }
    BackHandler(enabled = path.size > 1) { path = path.dropLast(1) }
    key(path.size) {
        Column(if (scrolls) modifier.verticalScroll(rememberScrollState()) else modifier) {
            if (path.size > 1) {
                MenuRow(shown.title.orEmpty(), icon = R.drawable.ic_back, isHeading = true, iconText = stringResource(R.string.back)) { path = path.dropLast(1) }
                HorizontalDivider()
            } else if (shown.title != null) {
                Text(shown.title, Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            for (entry in entries) {
                when (entry) {
                    is MenuDivider -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    is SubmenuEntry -> MenuRow(entry.title, opens = true) { path = path + Menu(entry.title, entry.entries) }
                    is ActionEntry -> MenuRow(entry.title, detail = entry.detail, isEnabled = entry.isEnabled, isOn = entry.isOn) {
                        onClose()
                        entry.run()
                    }
                    is CommandEntry -> commands[entry.id]?.let { command ->
                        MenuRow(entry.title ?: command.title, trailing = describe(entry.id), isEnabled = entry.isEnabled, isOn = entry.isOn) {
                            onClose()
                            commands.perform(entry.id)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuRow(
    title: String, detail: String? = null, trailing: String? = null, icon: Int? = null, iconText: String? = null, isHeading: Boolean = false,
    isEnabled: Boolean = true, isOn: Boolean? = null, opens: Boolean = false, onClick: () -> Unit,
) {
    val submenu = stringResource(R.string.opens_submenu)
    Row(
        Modifier.fillMaxWidth().clickable(enabled = isEnabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = 6.dp).alpha(if (isEnabled) 1f else 0.4f)
            .semantics(mergeDescendants = true) {
                if (isHeading) heading()
                if (opens) stateDescription = submenu
                if (isOn != null) toggleableState = ToggleableState(isOn)
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(painterResource(icon), iconText, Modifier.padding(end = 16.dp).size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (trailing != null) {
            Text(trailing, Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (isOn == true) Icon(painterResource(R.drawable.ic_check), null, Modifier.padding(start = 12.dp).size(20.dp), tint = MaterialTheme.colorScheme.primary)
        if (opens) Icon(painterResource(R.drawable.ic_next), null, Modifier.padding(start = 12.dp).size(20.dp))
    }
}

/** Keeps a menu's place in the bar when it is shown as a drop-down. */
@Composable
fun MenuAnchor(menu: Menu?, isWide: Boolean, commands: CommandRegistry, describe: (String) -> String?, onClose: () -> Unit, button: @Composable () -> Unit) {
    Box {
        button()
        if (menu != null) {
            if (isWide) MenuDropDown(menu, commands, describe, onClose) else MenuSheet(menu, commands, describe, onClose)
        }
    }
}
