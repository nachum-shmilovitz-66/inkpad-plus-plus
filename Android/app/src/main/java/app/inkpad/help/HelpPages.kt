package app.inkpad.help

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.ui.FilledAction
import app.inkpad.ui.OutlinedAction
import app.inkpad.ui.Page
import app.inkpad.ui.SettingsCard

/** Send Feedback stands above the topics. */
@Composable
fun HelpTopicsPage(topics: List<HelpTopic>, onClose: () -> Unit, onFeedback: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val open = topics.firstOrNull { it.id == openId }
    if (open != null) {
        Page(open.title, { openId = null }) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (paragraph in open.body) Text(paragraph, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        return
    }
    Page(stringResource(R.string.help_title), onClose) {
        OutlinedAction(stringResource(R.string.help_feedback_command), Modifier.fillMaxWidth(), onClick = onFeedback)
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.help_search)) },
            trailingIcon = if (query.isEmpty()) {
                null
            } else {
                { IconButton({ query = "" }) { Icon(painterResource(R.drawable.ic_help_remove), stringResource(R.string.help_search_clear)) } }
            },
        )
        val found = remember(topics, query) { HelpTopics.search(topics, query) }
        if (found.isEmpty()) Text(stringResource(R.string.help_nothing_found, query.trim()))
        Column {
            for (topic in found) {
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { openId = topic.id }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { Text(topic.title, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

private const val SOURCE = "https://github.com/nachum-shmilovitz-66/inkpad-plus-plus"

@Composable
internal fun AboutPage(help: HelpFeature, onClose: () -> Unit) = Page(stringResource(R.string.help_about_title), onClose) {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        AppIcon()
        Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.help_about_version, help.version), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.help_about_what), textAlign = TextAlign.Center)
        Text(stringResource(R.string.help_about_maker), style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedAction(stringResource(R.string.help_feedback_command), onClick = help::showFeedback)
            OutlinedAction(stringResource(R.string.help_title)) { help.show(HelpPage.HELP) }
        }
        val licence = stringResource(R.string.help_about_free)
        Text(licence, Modifier.padding(top = 12.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            TextButton({ help.openLink(SOURCE) }) { Text(stringResource(R.string.help_about_source)) }
            TextButton({ help.show(HelpPage.LICENCES) }) { Text(stringResource(R.string.help_about_licences)) }
        }
    }
}

/** The launcher's icon: Compose can't draw an adaptive one, so its two layers are put together here. */
@Composable
private fun AppIcon() {
    // The colors of drawable/ic_launcher_background.
    val tile = Brush.verticalGradient(listOf(Color(0xFF3A4560), Color(0xFF161B27)))
    Box(Modifier.size(96.dp).clip(RoundedCornerShape(22.dp)).background(tile), contentAlignment = Alignment.Center) {
        // Of a layer's 108 parts, 72 are seen.
        Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(144.dp))
    }
}

/** NOTICE and the GPL, as they come with the source. */
/** The last card of Settings. */
@Composable
internal fun HelpCard(help: HelpFeature) = SettingsCard(stringResource(R.string.help_menu)) {
    for ((title, page) in listOf(R.string.help_feedback_command to HelpPage.FEEDBACK, R.string.help_command to HelpPage.HELP, R.string.help_about_command to HelpPage.ABOUT)) {
        val open = { if (page == HelpPage.FEEDBACK) help.showFeedback() else help.show(page) }
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = open), Alignment.CenterStart) { Text(stringResource(title)) }
    }
}

@Composable
internal fun LicencesPage(notice: String, licence: String, onClose: () -> Unit) =
    Page(stringResource(R.string.help_licences_title), onClose, scrolls = false) {
        val parts = remember(notice, licence) {
            (notice + "\n\n" + licence).split(Regex("""\n\s*\n""")).map { it.trim('\n') }.filter { it.isNotBlank() }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                val libraries = stringResource(R.string.help_licences_libraries)
                Text(libraries, Modifier.padding(top = 16.dp), style = MaterialTheme.typography.bodyMedium)
            }
            // Long lines are broken for a wide window, so they are joined; headings and lists keep theirs.
            items(parts) { part ->
                val lines = part.lines()
                val broken = !part.startsWith("  ") && lines.first().length > 60
                Text(if (broken) lines.joinToString(" ") else part, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

/** Shows once, after an update, what changed since the version this person had. */
@Composable
internal fun ChangesCard(help: HelpFeature) {
    val plan = help.changes ?: return
    LaunchedEffect(plan) { help.rememberVersion() }
    val text = if (plan.since != null) R.string.help_changes_since else R.string.help_changes_in
    val title = stringResource(text, plan.since ?: help.version)
    SettingsCard(title, Modifier.padding(12.dp)) {
        // A long list scrolls inside the card, and OK stays reachable.
        Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (version in plan.changes) {
                if (plan.since != null) {
                    Text(version.version, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                }
                for (line in version.lines.take(Changes.MAX_LINES)) Text(line, style = MaterialTheme.typography.bodyMedium)
            }
        }
        FilledAction(stringResource(R.string.ok), onClick = help::closeChanges)
    }
}
