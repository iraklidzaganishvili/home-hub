package com.ikohub.agenda

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.*

@Composable
internal fun AgendaList(page: AgendaPage, list: LazyListState, onOpen: (String) -> Unit, onTick: (String) -> Unit, onFold: () -> Unit,
    onMail: (Long) -> Unit, onAdd: (Long) -> Unit, onDecline: (Long) -> Unit, onMove: (String, Long) -> Unit, onDrop: (String) -> Unit) {
    // The bottom is free for Add and the Undo bar.
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(start = HubSpace.gutter, end = HubSpace.gutter, bottom = 150.dp)) {
        // One day's list has no heading, whose own space sets the others off.
        item(key = "top", contentType = "top") { Spacer(Modifier.height(if (page.day == null) 4.dp else HubSpace.l)) }
        if (page.empty) item(key = "clear", contentType = "empty") {
            HubEmpty(Glyphs.CheckCircle, "Nothing to do", hubItem(Modifier.padding(vertical = 24.dp)),
                text = "No to-dos, and nothing on the calendar soon.", tone = HubTone.Good)
        }
        items(page.rows, key = AgendaRow::key, contentType = { it::class }) { row ->
            when (row) {
                is HeadingRow -> HubSection(row.title, hubItem(Modifier.padding(top = if (row.first) 0.dp else 16.dp, bottom = 2.dp)))
                is TodoRow -> TodoLine(row, hubItem(), { onOpen(row.id) }) { onTick(row.id) }
                is AskRow -> AskLine(row, hubItem(), { onOpen(row.todo.id) }, { onTick(row.todo.id) }, { onMove(row.todo.id, it) }) { onDrop(row.todo.id) }
                is EventRow -> EventLine(row, hubItem()) { onOpen(row.id) }
                is OfferRow -> OfferLine(row, hubItem(), { row.mailId?.let(onMail) }, { onAdd(row.id) }) { onDecline(row.id) }
                is NowRow -> NowLine(row, hubItem())
                is NoteRow -> Text(row.text, hubItem(Modifier.fillMaxWidth().padding(horizontal = 4.dp)),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                is DoneFold -> FoldLine(row, hubItem(Modifier.padding(top = 24.dp)), onFold)
            }
        }
    }
}

/** A row's part of its group's card; the corners glide when a neighbour comes or goes. */
@Composable
private fun Modifier.groupPart(place: RowPlace, inset: Dp, rule: Boolean = true): Modifier {
    val shape = rememberPlaceShape(place)
    val fill = MaterialTheme.colorScheme.surfaceContainer
    val ink = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (rule) 0.55f else 0f)
    return clip(shape).drawBehind {
        drawRect(fill)
        drawLine(ink, Offset(inset.toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f, alpha = shape.joined)
    }
}

/** Left edge of the titles: after the circle, or after a column of times that grows with the font. */
private val narrowLead = 54.dp
private val wideLead: Dp @Composable get() =
    // From the text's own size: Android hardly scales large ones, so 58.sp would stay as it is while the times grow.
    with(LocalDensity.current) { HubType.meta.fontSize.toDp() } * 4.7f + 28.dp

@Composable
private fun TodoLine(row: TodoRow, modifier: Modifier, onOpen: () -> Unit, part: Boolean = true, onTick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val lead = if (row.wide) wideLead else narrowLead
    val ink by animateColorAsState(if (row.ticked) c.onSurfaceVariant else c.onSurface, HubMotion.fade(), label = "title")
    Row(modifier.fillMaxWidth().then(if (part) Modifier.groupPart(row.place, lead) else Modifier)
        .clickable(onClickLabel = "Open", role = Role.Button, onClick = onOpen)
        .heightIn(min = 60.dp).padding(end = HubSpace.l), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(lead).padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
            if (row.repeats) Box(Modifier.size(HubSpace.touch), contentAlignment = Alignment.Center) { Glyph(Glyphs.Refresh, c.onSurfaceVariant, 18.dp, description = "Repeats") }
            else TickTarget(row, onTick)
        }
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(row.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (row.bits.isNotEmpty()) BitLine(row.bits, Modifier.padding(top = 1.dp), quiet = row.ticked)
        }
    }
}

/** The to-do as it always looks, with the answers under it: most of these were done and never ticked. */
@Composable
private fun AskLine(row: AskRow, modifier: Modifier, onOpen: () -> Unit, onTick: () -> Unit, onMove: (Long) -> Unit, onDrop: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val busy = row.todo.ticked
    Column(modifier.fillMaxWidth().groupPart(row.todo.place, narrowLead)) {
        TodoLine(row.todo, Modifier, onOpen, part = false, onTick)
        FlowRow(Modifier.padding(start = narrowLead, end = HubSpace.l, bottom = HubSpace.m), horizontalArrangement = Arrangement.spacedBy(HubSpace.s),
            verticalArrangement = Arrangement.spacedBy(HubSpace.s)) {
            row.choices.forEach { choice -> SmallButton(choice.label, row.todo.title, busy, c.primary) { onMove(choice.start) } }
            SmallButton("Drop it", row.todo.title, busy, c.onSurfaceVariant, onDrop)
        }
    }
}

/** 48 dp to hit, 24 dp to see. */
@Composable
private fun TickTarget(row: TodoRow, onTick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ring = if (row.urgent && !row.ticked) c.error else if (row.closed) c.outline else c.primary
    val fill = if (row.closed) c.surfaceContainerHighest else c.primary
    val on = animateFloatAsState(if (row.ticked) 1f else 0f, HubMotion.snap(), label = "tick")
    Box(Modifier.size(HubSpace.touch).clip(CircleShape).toggleable(row.ticked, role = Role.Checkbox) { onTick() }
        .semantics { contentDescription = "Done: ${row.title}" }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(24.dp).drawBehind {
            val line = 2.dp.toPx()
            drawCircle(ring, (size.minDimension - line) / 2, style = Stroke(line))
            if (on.value > 0f) drawCircle(fill, size.minDimension / 2 * on.value.coerceIn(0f, 1f))
        }, contentAlignment = Alignment.Center) {
            Glyph(Glyphs.Tick, if (row.closed) c.onSurfaceVariant else c.onPrimary, 16.dp, Modifier.graphicsLayer {
                alpha = on.value.coerceIn(0f, 1f); scaleX = 0.6f + 0.4f * on.value; scaleY = scaleX
            })
        }
    }
}

/** One quiet line; only the piece that matters has a colour. [quiet]: none has. */
@Composable
internal fun BitLine(bits: List<Bit>, modifier: Modifier = Modifier, quiet: Boolean = false) {
    val base = MaterialTheme.colorScheme.onSurfaceVariant
    val colors = bits.map { if (quiet || it.tone == HubTone.Neutral) base else it.tone.color }
    val text = remember(bits, colors) {
        buildAnnotatedString {
            bits.forEachIndexed { index, bit ->
                if (index > 0) append(" · ")
                withStyle(SpanStyle(color = colors[index])) { append(bit.text) }
            }
        }
    }
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = base, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun EventLine(row: EventRow, modifier: Modifier, onOpen: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val lead = if (row.time != null) wideLead else narrowLead
    val live = row.soon == "now"
    Row(modifier.fillMaxWidth().groupPart(row.place, lead, rule = !row.underLine).clickable(onClickLabel = "Open", role = Role.Button, onClick = onOpen)
        .graphicsLayer { alpha = if (row.past) 0.5f else 1f }.heightIn(min = 60.dp).padding(end = HubSpace.l), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(lead).padding(start = HubSpace.l), contentAlignment = Alignment.CenterStart) {
            if (row.time != null) Text(row.time, style = HubType.meta, color = if (live) c.onSurface else c.onSurfaceVariant, maxLines = 1, softWrap = false)
            else Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { Glyph(Glyphs.Calendar, c.onSurfaceVariant, 18.dp) }
        }
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(row.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = c.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (row.line != null) Text(row.line, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (row.soon != null) HubPill(row.soon, modifier = Modifier.padding(start = HubSpace.s))
    }
}

/** An offer, not a to-do yet: no circle, no filled button, so what he has to do stays louder. */
@Composable
private fun OfferLine(row: OfferRow, modifier: Modifier, onMail: () -> Unit, onAdd: () -> Unit, onDecline: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().groupPart(row.place, HubSpace.l)
        .clickable(enabled = row.mailId != null, onClickLabel = "Open the email", role = Role.Button, onClick = onMail)
        .animateContentSize(HubMotion.move()).padding(start = HubSpace.l, end = HubSpace.l, top = 11.dp, bottom = HubSpace.m)) {
        Text(row.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (row.why != null) Text(row.why, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (row.bits.isNotEmpty()) BitLine(row.bits, Modifier.padding(top = 1.dp))
        if (row.trouble != null) Text(row.trouble, Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall, color = HubTone.Warn.color)
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(HubSpace.s)) {
            SmallButton(if (row.busy) "Adding" else "Add", row.title, row.busy, c.primary, onAdd)
            SmallButton("Not needed", row.title, row.busy, c.onSurfaceVariant, onDecline)
        }
    }
}

/** The kit's tonal button, lower: a few under every row at full height would outweigh the to-dos. [of]: what it is about, for a screen reader. */
@Composable
private fun SmallButton(text: String, of: String, busy: Boolean, ink: Color, onClick: () -> Unit) {
    val shown = if (busy) ink.copy(alpha = 0.6f) else ink
    Row(Modifier.hubPress(HubShape.pill, enabled = !busy, onClick = onClick).background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .semantics { contentDescription = "$text: $of" }.heightIn(min = 36.dp).padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (text == "Adding") CircularProgressIndicator(Modifier.padding(end = HubSpace.s).size(14.dp), color = shown, strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.labelLarge, color = shown, maxLines = 1)
    }
}

/** Between what has started and what is to come. Not red: red is for what the user is late with. */
@Composable
private fun NowLine(row: NowRow, modifier: Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface
    val lead = wideLead
    Row(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(vertical = 2.dp)
        .clearAndSetSemantics { contentDescription = "Now, ${row.time}" }, verticalAlignment = Alignment.CenterVertically) {
        Text(row.time, Modifier.width(lead).padding(start = HubSpace.l), style = HubType.meta, color = ink, maxLines = 1, softWrap = false)
        Box(Modifier.weight(1f).height(8.dp).drawBehind {
            val y = size.height / 2
            drawCircle(ink, 3.dp.toPx(), Offset(3.dp.toPx(), y))
            drawLine(ink, Offset(3.dp.toPx(), y), Offset(size.width - 16.dp.toPx(), y), 1.5.dp.toPx())
        })
    }
}

@Composable
private fun FoldLine(row: DoneFold, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val turn = animateFloatAsState(if (row.open) 180f else 0f, HubMotion.move(), label = "turn")
    Row(modifier.fillMaxWidth().groupPart(if (row.open) RowPlace.First else RowPlace.Only, HubSpace.l).clickable(role = Role.Button, onClick = onClick)
        .semantics { stateDescription = if (row.open) "Shown" else "Hidden" }
        .heightIn(min = HubSpace.touch).padding(horizontal = HubSpace.l), verticalAlignment = Alignment.CenterVertically) {
        Text("Done", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        Text("  ${row.count}", Modifier.weight(1f), style = HubType.meta, color = c.onSurfaceVariant)
        Glyph(Glyphs.ChevronDown, c.onSurfaceVariant, 18.dp, Modifier.graphicsLayer { rotationZ = turn.value })
    }
}

/** The list before its first items: the same cards and line places. */
@Composable
internal fun AgendaSkeleton() {
    Column(Modifier.fillMaxWidth().padding(horizontal = HubSpace.gutter).padding(top = 4.dp).clearAndSetSemantics { contentDescription = "Loading" }) {
        listOf(3, 2, 2).forEachIndexed { index, rows ->
            HubSkeleton(Modifier.padding(start = 4.dp, top = if (index == 0) 11.dp else 27.dp, bottom = 12.dp).size(76.dp, 14.dp), HubShape.small)
            HubSkeleton(Modifier.fillMaxWidth().height(61.dp * rows))
        }
    }
}
