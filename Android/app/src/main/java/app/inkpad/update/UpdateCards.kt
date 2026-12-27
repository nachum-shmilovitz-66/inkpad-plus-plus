package app.inkpad.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.ui.FilledAction
import app.inkpad.ui.OutlinedAction
import app.inkpad.ui.Page
import app.inkpad.ui.SettingsCard
import app.inkpad.ui.SwitchRow
import java.text.DateFormat
import java.util.Date

/** The green dot of an update: 12 dp, with a ring of 2 dp in the [bar]'s color. */
@Composable
fun GearDot(modifier: Modifier = Modifier, bar: Color = MaterialTheme.colorScheme.surfaceContainer) {
    val green = if (bar.luminance() < 0.5f) Color(0xFF30D158) else Color(0xFF1F9D47)
    Box(modifier.size(16.dp).background(bar, CircleShape).padding(2.dp).background(green, CircleShape))
}

/** The settings button's picture, for an IconButton or a menu; its spoken name says when an update is known. */
@Composable
fun GearIcon(updateKnown: Boolean, bar: Color = MaterialTheme.colorScheme.surfaceContainer) {
    Box {
        val name = stringResource(if (updateKnown) R.string.help_gear_update else R.string.help_gear)
        Icon(painterResource(R.drawable.ic_help_gear), name, Modifier.size(24.dp))
        if (updateKnown) GearDot(Modifier.align(Alignment.TopEnd).offset(5.dp, (-5).dp), bar)
    }
}

/** The card on the first screen. Nothing when there is no news, or after "Later". */
@Composable
fun UpdateNotice(center: UpdateCenter, onUpdate: () -> Unit) {
    val version = center.memory.notice ?: return
    SettingsCard(modifier = Modifier.padding(12.dp)) {
        NewVersion(version, center.version)
        Buttons {
            FilledAction(stringResource(R.string.help_update_now), onClick = onUpdate)
            TextAction(stringResource(R.string.help_update_later), center::later)
        }
    }
}

/** Only the Updates card, for a window without a settings page of its own. */
@Composable
fun UpdatesPage(center: UpdateCenter, onClose: () -> Unit) = Page(stringResource(R.string.help_updates), onClose) { UpdatesCard(center) }

@Composable
fun UpdatesCard(center: UpdateCenter) {
    val state = center.state
    // Once per download, and only while the person looks at the card.
    LaunchedEffect(state) { if (state is UpdateState.Ready) center.offer() }
    SettingsCard(stringResource(R.string.help_updates)) {
        when (state) {
            UpdateState.Idle -> Resting(center)
            UpdateState.Checking -> Titles(stringResource(R.string.help_update_checking))
            is UpdateState.CheckFailed -> {
                Titles(stringResource(R.string.help_update_check_failed), checkReason(state))
                OutlinedAction(stringResource(R.string.help_update_try_again)) { center.look(byHand = true) }
            }
            UpdateState.NeedsPermission -> {
                NewVersion(center.memory.known.orEmpty(), center.version)
                Text(stringResource(R.string.help_update_permission), style = MaterialTheme.typography.bodyMedium)
                FilledAction(stringResource(R.string.help_update_permission_open), onClick = center::askPermission)
            }
            is UpdateState.Downloading -> {
                Titles(stringResource(R.string.help_update_downloading, state.version))
                LinearProgressIndicator({ state.percent / 100f }, Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Second(stringResource(R.string.help_update_percent, state.percent), Modifier.weight(1f))
                    TextAction(stringResource(R.string.cancel), center::cancel)
                }
            }
            is UpdateState.Ready -> {
                Titles(
                    stringResource(R.string.help_update_ready, state.version),
                    stringResource(if (state.blocked) R.string.help_update_no_installer else R.string.help_update_ready_hint),
                )
                Buttons {
                    FilledAction(stringResource(R.string.help_update_install), onClick = center::install)
                    if (state.blocked) TextAction(stringResource(R.string.help_update_page), { center.openPage() })
                }
            }
            is UpdateState.DownloadFailed -> {
                Titles(stringResource(R.string.help_update_download_failed), downloadReason(state))
                Buttons {
                    OutlinedAction(stringResource(R.string.help_update_try_again), onClick = center::start)
                    TextAction(stringResource(R.string.help_update_page), { center.openPage() })
                }
            }
        }
        SwitchRow(stringResource(R.string.help_update_look), center.lookOnOpen, onChange = center::setLooksOnOpen)
    }
}

@Composable
private fun Resting(center: UpdateCenter) {
    val memory = center.memory
    if (memory.known != null) {
        NewVersion(memory.known, center.version)
        for (line in memory.notes) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("•", style = MaterialTheme.typography.bodyMedium)
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
        }
        FilledAction(stringResource(R.string.help_update_download), onClick = center::start)
        return
    }
    if (memory.lastChecked == 0L) {
        Titles(stringResource(R.string.help_update_never), stringResource(R.string.help_update_you_have, center.version))
    } else {
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(memory.lastChecked))
        Titles(stringResource(R.string.help_update_newest, center.version), stringResource(R.string.help_update_last_checked, time))
    }
    OutlinedAction(stringResource(R.string.help_update_check)) { center.look(byHand = true) }
}

@Composable
private fun checkReason(failed: UpdateState.CheckFailed) = when (failed.failure) {
    CheckFailure.OFFLINE -> stringResource(R.string.help_update_connection)
    CheckFailure.LIMITED -> stringResource(R.string.help_update_limited, hour(failed.until))
    CheckFailure.NO_FILE -> stringResource(R.string.help_update_no_file)
    CheckFailure.OTHER -> stringResource(R.string.help_update_unclear)
}

@Composable
private fun downloadReason(failed: UpdateState.DownloadFailed) = when (failed.reason) {
    DownloadFailure.CONNECTION -> stringResource(R.string.help_update_connection)
    DownloadFailure.LIMITED -> stringResource(R.string.help_update_limited, hour(failed.until))
    DownloadFailure.NO_ROOM -> stringResource(R.string.help_update_no_room)
    DownloadFailure.REJECTED -> stringResource(R.string.help_update_rejected)
}

private fun hour(time: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(time))

@Composable
private fun NewVersion(version: String, current: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_help_update), null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
        Titles(stringResource(R.string.help_update_available, version), stringResource(R.string.help_update_you_have, current))
    }
}

/** Read aloud when it changes: a check and a download end without a tap. */
@Composable
private fun Titles(title: String, second: String? = null) {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (second != null) Second(second)
    }
}

@Composable
private fun Second(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun TextAction(text: String, onClick: () -> Unit) = TextButton(onClick, Modifier.heightIn(min = 48.dp)) { Text(text) }

/** Side by side; with large text they wrap. */
@Composable
private fun Buttons(content: @Composable () -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
