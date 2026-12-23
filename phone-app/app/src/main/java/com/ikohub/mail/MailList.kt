package com.ikohub.mail

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.*

@Composable
internal fun MailList(view: MailView, modifier: Modifier = Modifier, onAll: () -> Unit, unsorted: Int = 0, onOpen: (Long) -> Unit) {
    val page = view.page
    val scope = rememberCoroutineScope()
    LazyColumn(modifier.fillMaxSize(), view.list, contentPadding = PaddingValues(start = HubSpace.gutter, end = HubSpace.gutter, bottom = 24.dp)) {
        // The list is anchored to this: mail that arrives while the top is on screen slides in under it instead of above the view.
        item(key = "top", contentType = "top") { Spacer(Modifier.height(4.dp)) }
        when {
            page == null && view.problem == null -> item(key = "loading", contentType = "loading") { MailSkeleton(hubItem()) }
            page == null -> item(key = "trouble", contentType = "empty") {
                Middle(hubItem(Modifier.fillParentMaxSize())) { HubEmpty(Glyphs.WifiOff, view.problem.orEmpty().substringBefore(". ").removeSuffix("."),
                    text = if (view.problem == UNREACHABLE) "Check that this phone is online and Tailscale is on." else view.problem.orEmpty().substringAfter(". ", "").ifEmpty { null }, tone = HubTone.Bad, action = "Try again") { view.gate.pull(scope) } }
            }
            page.items.isEmpty() && page.next == null && !view.triage -> item(key = "none", contentType = "empty") {
                Middle(hubItem(Modifier.fillParentMaxSize())) {
                    if (view.words.isNotEmpty()) HubEmpty(Glyphs.Search, "No mail matches \"${view.words}\"",
                        text = if (view.filter == MailFilter.All) "Try fewer or other words." else "Only ${view.filter.label} was searched.",
                        action = if (view.filter == MailFilter.All) null else "Search all mail", onAction = onAll)
                    else HubEmpty(Glyphs.Inbox, "No mail here yet")
                }
            }
            else -> {
                items(view.entries, key = MailEntry::key, contentType = { it::class }) { entry ->
                    when (entry) {
                        is MailHeading -> HubSection(entry.title, hubItem(Modifier.padding(top = if (entry == view.entries.first()) 0.dp else 14.dp, bottom = 2.dp)), count = entry.count)
                        is MailLine -> MailRow(entry, view.filter, view.triage, hubItem()) { onOpen(entry.mail.id) }
                        is MailFold -> FoldRow(entry, hubItem()) { view.toggle(entry.id) }
                        MailClear -> HubEmpty(if (unsorted > 0) Glyphs.Inbox else Glyphs.CheckCircle, if (unsorted > 0) "Nothing needs you so far" else "Nothing needs you", hubItem(),
                            text = when (unsorted) { 0 -> "No urgent or important mail is waiting."; 1 -> "1 new email is not sorted yet."; else -> "$unsorted new emails are not sorted yet." },
                            tone = if (unsorted > 0) HubTone.Neutral else HubTone.Good, action = "See all mail", onAction = onAll)
                    }
                }
                if (view.olderProblem) item(key = "older", contentType = "older") {
                    HubNotice("Older mail could not be loaded.", hubItem(Modifier.padding(top = 12.dp)), action = "Retry") { view.retryOlder() }
                } else if (page.next != null && (!view.triage || EARLIER in view.unfolded)) item(key = "older", contentType = "older") {
                    MailSkeleton(hubItem(Modifier.padding(top = 12.dp)), rows = 2, heading = false)
                }
            }
        }
    }
}

@Composable
private fun Middle(modifier: Modifier, content: @Composable () -> Unit) = Box(modifier.padding(bottom = 48.dp), contentAlignment = Alignment.Center) { content() }

/** A row's part of its group's card; the corners glide when a neighbour comes or goes. */
@Composable
private fun Modifier.groupPart(place: RowPlace): Modifier {
    val shape = rememberPlaceShape(place)
    val fill = MaterialTheme.colorScheme.surfaceContainer
    val rule = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    return clip(shape).drawBehind {
        drawRect(fill)
        drawLine(rule, Offset(HubSpace.l.toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f, alpha = shape.joined)
    }
}

internal fun levelTone(mail: MailItem): HubTone? = when { mail.urgent -> HubTone.Bad; mail.strong -> HubTone.Warn; else -> null }

/** [triage]: everything there is important, so only urgent is marked. */
@Composable
private fun MailRow(line: MailLine, filter: MailFilter, triage: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val mail = line.mail
    val c = MaterialTheme.colorScheme
    val tone = levelTone(mail)?.takeIf { mail.urgent || !triage }
    Column(modifier.fillMaxWidth().groupPart(line.place).clickable(role = Role.Button, onClick = onClick)
        .graphicsLayer { alpha = if (mail.junk) 0.6f else 1f }.padding(horizontal = HubSpace.l, vertical = 11.dp)) {
        Row(Modifier.heightIn(min = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tone != null) HubDot(tone, Modifier.padding(end = 7.dp).semantics { contentDescription = if (mail.urgent) "Urgent" else "Important" })
            Row(Modifier.weight(1f).padding(end = HubSpace.m)) {
                Text(mail.sender, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (mail.mailbox != "Gmail" && mail.mailbox != filter.query["mailbox"])
                    Text(" · ${mail.mailbox}", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1)
            }
            if (line.byDue && line.due != null) HubPill(line.due.text, line.due.tone)
            else Text(line.time, style = HubType.meta, color = c.onSurfaceVariant, maxLines = 1)
        }
        Text(mail.subject, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyLarge, color = c.onSurface,
            fontWeight = if (mail.strong) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (mail.summary.isNotEmpty()) Text(mail.summary, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
            maxLines = if (mail.strong) 2 else 1, overflow = TextOverflow.Ellipsis)
        if (!line.byDue) line.due?.let { HubPill(it.text, it.tone, Modifier.padding(top = 7.dp)) }
    }
}

@Composable
private fun FoldRow(fold: MailFold, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val turn = animateFloatAsState(if (fold.open) 180f else 0f, HubMotion.move(), label = "turn")
    Row(modifier.fillMaxWidth().groupPart(fold.place).clickable(role = Role.Button, onClick = onClick)
        .semantics { stateDescription = if (fold.open) "Shown" else "Hidden" }
        .heightIn(min = HubSpace.touch).padding(start = HubSpace.l, end = HubSpace.l), verticalAlignment = Alignment.CenterVertically) {
        Text(fold.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        Glyph(Glyphs.ChevronDown, c.onSurfaceVariant, 18.dp, Modifier.graphicsLayer { rotationZ = turn.value })
    }
}

/** The list before its first mail: the same card, row heights and line places. */
@Composable
internal fun MailSkeleton(modifier: Modifier = Modifier, rows: Int = 6, heading: Boolean = true) {
    val pulse = rememberInfiniteTransition(label = "skeleton").animateFloat(1f, 0.45f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "skeleton")
    val bar = MaterialTheme.colorScheme.surfaceContainerHighest
    @Composable fun Bar(width: Float, height: Int, top: Int) =
        Box(Modifier.padding(top = top.dp).fillMaxWidth(width).height(height.dp).graphicsLayer { alpha = pulse.value }.clip(HubShape.small).background(bar))
    Column(modifier.fillMaxWidth()) {
        if (heading) Box(Modifier.padding(bottom = 2.dp, start = 4.dp).height(36.dp), contentAlignment = Alignment.CenterStart) { Bar(0.24f, 15, 0) }
        repeat(rows) { index ->
            Column(Modifier.fillMaxWidth().groupPart(RowPlace.of(index, rows)).height(82.dp).padding(start = HubSpace.l, end = HubSpace.l)) {
                Bar(if (index % 2 == 0) 0.42f else 0.3f, 10, 15); Bar(if (index % 3 == 1) 0.72f else 0.88f, 13, 9); Bar(0.95f, 10, 9)
            }
        }
    }
}
