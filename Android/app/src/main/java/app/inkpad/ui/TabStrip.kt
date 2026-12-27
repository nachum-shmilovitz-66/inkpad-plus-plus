package app.inkpad.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.inkpad.R
import app.inkpad.app.Document
import kotlin.math.abs
import kotlin.math.roundToInt

/** What a tab strip can ask for. */
class TabActions(val select: (Int) -> Unit, val close: (Document) -> Unit, val move: (Int, Int) -> Unit, val menu: (Document) -> Unit)

/**
 * A view's tabs: a tap shows the document, the cross closes it, a long press opens the tab's menu, and
 * dragging after the long press moves the tab.
 */
@Composable
fun TabStrip(documents: List<Document>, active: Int?, hasFocus: Boolean, actions: TabActions, modifier: Modifier = Modifier) {
    val list = rememberLazyListState()
    val width by remember { derivedStateOf { list.layoutInfo.viewportSize.width } }
    // Also after the window became narrower.
    LaunchedEffect(active, documents.size, width) {
        val index = active ?: return@LaunchedEffect
        val info = list.layoutInfo
        val tab = info.visibleItemsInfo.firstOrNull { it.index == index }
        if (tab == null || tab.offset < 0 || tab.offset + tab.size > info.viewportEndOffset) list.animateScrollToItem(index)
    }
    var dragged: Document? by remember { mutableStateOf(null) }
    var distance by remember { mutableFloatStateOf(0f) }
    val haptics = LocalHapticFeedback.current
    val slop = LocalViewConfiguration.current.touchSlop
    LazyRow(modifier.fillMaxWidth().height(TAB_HEIGHT).background(MaterialTheme.colorScheme.surfaceContainerHigh).testTag("tabs"), list) {
        itemsIndexed(documents, key = { _, document -> document.unsavedId }) { index, document ->
            val place by rememberUpdatedState(index)
            val isDragged = dragged === document
            Tab(
                document, isActive = index == active, hasFocus = hasFocus, onClose = { actions.close(document) },
                modifier = (if (isDragged) Modifier.zIndex(1f).offset { IntOffset(distance.roundToInt(), 0) } else Modifier.animateItem())
                    .pointerInput(document) {
                        var moved = false
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                dragged = document
                                distance = 0f
                                moved = false
                            },
                            onDragEnd = {
                                dragged = null
                                if (!moved) actions.menu(document)
                            },
                            onDragCancel = { dragged = null },
                        ) { change, amount ->
                            change.consume()
                            distance += amount.x
                            if (abs(distance) > slop) moved = true
                            val tabs = list.layoutInfo.visibleItemsInfo
                            val neighbour = tabs.firstOrNull { it.index == place + if (distance > 0) 1 else -1 }
                            if (neighbour != null && abs(distance) > neighbour.size / 2f) {
                                val from = place
                                distance += if (distance > 0) -neighbour.size else neighbour.size
                                actions.move(from, neighbour.index)
                            }
                        }
                    }
                    .selectable(index == active, role = Role.Tab) { actions.select(place) }
                    .semantics {
                        onLongClick(null) {
                            actions.menu(document)
                            true
                        }
                    },
            )
        }
    }
}

@Composable
private fun Tab(document: Document, isActive: Boolean, hasFocus: Boolean, onClose: () -> Unit, modifier: Modifier) {
    val colours = MaterialTheme.colorScheme
    val name = document.name
    val spoken = when {
        document.isModified -> stringResource(R.string.title_modified_spoken, name)
        document.isReadOnly -> stringResource(R.string.read_only_spoken, name)
        else -> name
    }
    Box(modifier.height(TAB_HEIGHT).background(if (isActive) colours.surface else colours.surfaceContainerHigh)) {
        // The focused view's active tab stands out when there are two views.
        if (isActive) {
            Box(Modifier.matchParentSize()) {
                Box(Modifier.fillMaxWidth().height(3.dp).background(if (hasFocus) colours.primary else colours.outlineVariant))
            }
        }
        Row(Modifier.fillMaxHeight().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (document.isReadOnly) Icon(painterResource(R.drawable.ic_lock), null, Modifier.padding(end = 4.dp).size(14.dp), tint = colours.onSurfaceVariant)
            Text(
                if (document.isModified) stringResource(R.string.title_modified, name) else name,
                Modifier.widthIn(max = 200.dp).semantics { contentDescription = spoken },
                color = if (isActive) colours.onSurface else colours.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
            val close = stringResource(R.string.close_named, name)
            Box(
                Modifier.fillMaxHeight().size(TAB_HEIGHT).clickable(role = Role.Button, onClick = onClose).semantics { contentDescription = close },
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(R.drawable.ic_close), null, Modifier.size(16.dp), tint = colours.onSurfaceVariant) }
        }
    }
}

private val TAB_HEIGHT = 40.dp
