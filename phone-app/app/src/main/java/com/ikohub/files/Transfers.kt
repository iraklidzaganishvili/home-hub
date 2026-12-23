package com.ikohub.files

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.Transfer
import com.ikohub.ui.kit.*
import kotlinx.coroutines.delay

/** The strip above the bottom bar, in words. [share] = how much of what is moving is done, null when unknown. */
@Immutable
internal data class Strip(val title: String, val line: String, val glyph: Glyphs, val tone: HubTone, val running: Boolean,
    val share: Float? = null, val retry: Long? = null, val open: Transfer? = null)

/** What is moving now; else the newest problem, else the newest finished file, of those after [seen]. Null = no strip. */
internal fun stripOf(list: List<Transfer>, seen: Long): Strip? {
    val moving = list.filter(Transfer::running)
    if (moving.isNotEmpty()) {
        val one = moving.singleOrNull()
        val up = moving.all(Transfer::up)
        val sized = moving.filter { (it.total ?: 0) > 0 }
        val total = sized.sumOf { it.total ?: 0 }
        val done = sized.sumOf { it.done.coerceAtMost(it.total ?: 0) }
        return Strip(
            one?.name ?: when { up -> "Sending ${moving.size} files"; moving.none(Transfer::up) -> "Downloading ${moving.size} files"; else -> "${moving.size} files on the way" },
            when {
                one != null -> progressWords(one)
                done > 0 -> "${formatSize(done)} so far, ${moving.count(Transfer::waiting)} waiting"
                else -> moving.lastOrNull { !it.waiting }?.name ?: "Starting"
            },
            if (up) Glyphs.Upload else Glyphs.Download, HubTone.Accent, true, if (total > 0) done.toFloat() / total else null)
    }
    val fresh = list.filter { it.id > seen && !it.canceled }
    fresh.firstOrNull(Transfer::error)?.let { return Strip(it.name, it.status, Glyphs.Error, HubTone.Bad, false, retry = it.id) }
    return fresh.firstOrNull()?.let { Strip(it.name, it.status, Glyphs.Tick, HubTone.Good, false, open = it.takeIf { t -> t.download != null }) }
}

/** "12.3 MB of 30 MB", or what it is waiting for. */
internal fun progressWords(transfer: Transfer): String {
    val total = transfer.total ?: 0
    return when {
        !transfer.running || transfer.done <= 0 -> transfer.status
        total <= 0 -> "${formatSize(transfer.done)} so far"
        transfer.up && transfer.done >= total -> "Almost there, it is being saved"
        else -> "${formatSize(transfer.done)} of ${formatSize(total)}"
    }
}

/** Floats over the list at the thumb: the strip while there is something to say, and always the one way to send. */
@Composable
internal fun Dock(machine: FileMachine, transfers: State<List<Transfer>>, look: FilesLook, act: FilesActions) {
    val strip by remember(transfers, look) { derivedStateOf { stripOf(transfers.value, look.seenTransfer) } }
    val now = strip
    val newest by remember(transfers) { derivedStateOf { transfers.value.maxOfOrNull { it.id } ?: 0 } }
    // Good news leaves by itself; a problem stays until he has looked at it.
    LaunchedEffect(newest, now?.running, now?.tone) { if (now != null && !now.running && now.tone == HubTone.Good) { delay(12_000); look.seenTransfer = newest } }
    val last = remember { arrayOfNulls<Strip>(1) }
    if (now != null) last[0] = now
    Row(Modifier.fillMaxWidth().padding(horizontal = HubSpace.gutter, vertical = HubSpace.m), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            androidx.compose.animation.AnimatedVisibility(now != null, enter = fadeIn(HubMotion.fade()) + scaleIn(HubMotion.move(), 0.94f),
                exit = fadeOut(HubMotion.fadeOut()) + scaleOut(HubMotion.move(), 0.94f)) {
                (now ?: last[0])?.let { StripCard(it, act) { look.seenTransfer = newest; act.transfers() } }
            }
        }
        Row(Modifier.padding(start = HubSpace.s).shadow(8.dp, HubShape.pill).height(54.dp)
            .hubPress(HubShape.pill, label = "Send to ${machine.label}", onClick = act.send).background(MaterialTheme.colorScheme.primary)
            .animateContentSize(HubMotion.move()).padding(horizontal = 17.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Glyphs.Upload, MaterialTheme.colorScheme.onPrimary, 20.dp, description = if (now != null) "Send to ${machine.label}" else null)
            AnimatedVisibility(now == null, enter = fadeIn(HubMotion.fade()) + expandHorizontally(HubMotion.move()), exit = fadeOut(HubMotion.fadeOut()) + shrinkHorizontally(HubMotion.move())) {
                Text("Send to ${machine.label}", Modifier.padding(start = 9.dp, end = 4.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimary, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun StripCard(strip: Strip, act: FilesActions, onExpand: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val share = animateFloatAsState(strip.share ?: 0f, HubMotion.value(), label = "strip")
    val accent = c.primary
    Row(Modifier.fillMaxWidth().shadow(8.dp, HubShape.card).hubPress(HubShape.card, label = "Show transfers", onClick = onExpand).background(c.surfaceContainerHighest)
        .drawBehind { if (strip.running && strip.share != null) drawRect(accent, Offset(0f, size.height - 3.dp.toPx()), Size(size.width * share.value, 3.dp.toPx())) }
        .heightIn(min = 54.dp).padding(start = 14.dp, end = if (strip.retry != null || strip.open != null) 4.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Crossfade(strip.glyph to strip.tone, animationSpec = HubMotion.fade(), label = "stripIcon") { (glyph, tone) -> Glyph(glyph, tone.color, 20.dp) }
        Column(Modifier.weight(1f).padding(horizontal = 11.dp, vertical = 7.dp)) {
            Text(strip.title, style = MaterialTheme.typography.titleSmall, color = c.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(strip.line, style = HubType.meta, color = if (strip.tone == HubTone.Bad) HubTone.Bad.color else c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when {
            strip.retry != null -> HubTextButton("Retry") { act.retry(strip.retry) }
            strip.open != null -> HubTextButton("Open") { act.openFile(strip.open) }
            else -> Glyph(Glyphs.ChevronUp, c.onSurfaceVariant, 18.dp)
        }
    }
}

/** Every transfer of this session: moving ones first (in the order they go), then finished ones, newest first. */
@Composable
internal fun TransfersSheet(list: List<Transfer>, act: FilesActions, onClose: () -> Unit) = Sheet(onClose) {
    val shown = remember(list) { list.filter(Transfer::running).sortedBy(Transfer::id) + list.filterNot(Transfer::running) }
    Row(Modifier.padding(start = HubSpace.gutter, end = 8.dp, bottom = HubSpace.s), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SheetTitle("Transfers") }
        if (list.any { !it.running }) HubTextButton("Clear finished", onClick = act.clear)
    }
    if (shown.isEmpty()) HubEmpty(Glyphs.Swap, "Nothing on the way", text = "Files you send or download show up here.")
    LazyColumn(Modifier.padding(horizontal = HubSpace.gutter).navigationBarsPadding(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = HubSpace.l)) {
        itemsIndexed(shown, key = { _, t -> t.id }, contentType = { _, _ -> "transfer" }) { index, transfer ->
            TransferRow(transfer, RowPlace.of(index, shown.size), act, hubItem())
        }
    }
}

@Composable
private fun TransferRow(transfer: Transfer, place: RowPlace, act: FilesActions, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    val rule = c.outlineVariant.copy(alpha = 0.55f)
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(place.top, place.top, place.bottom, place.bottom)).background(c.surfaceContainer)
        .drawBehind { if (place == RowPlace.Middle || place == RowPlace.Last) drawLine(rule, Offset(64.dp.toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f) }
        .animateContentSize(HubMotion.move()).padding(start = HubSpace.l, end = 6.dp, top = 10.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HubTile(when { transfer.error -> Glyphs.Error; transfer.canceled -> Glyphs.Close; transfer.running -> if (transfer.up) Glyphs.Upload else Glyphs.Download; else -> Glyphs.Tick },
                when { transfer.error -> HubTone.Bad; transfer.canceled -> HubTone.Neutral; transfer.running -> HubTone.Accent; else -> HubTone.Good })
            Column(Modifier.weight(1f).padding(horizontal = HubSpace.m)) {
                Text(transfer.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = c.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(progressWords(transfer), Modifier.padding(top = 1.dp), style = HubType.meta, color = if (transfer.error) HubTone.Bad.color else c.onSurfaceVariant,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            when {
                transfer.running -> HubIconButton(Glyphs.Close, "Cancel ${transfer.name}") { act.cancel(transfer.id) }
                transfer.download != null -> { HubIconButton(Glyphs.Share, "Share ${transfer.name}") { act.shareFile(transfer) }; HubTextButton("Open") { act.openFile(transfer) } }
                transfer.error || transfer.canceled -> { HubTextButton("Retry") { act.retry(transfer.id) }; HubIconButton(Glyphs.Close, "Remove ${transfer.name}") { act.dismiss(transfer.id) } }
                else -> Spacer(Modifier.size(1.dp))
            }
        }
        val total = transfer.total ?: 0
        if (transfer.running && !transfer.waiting && total > 0) HubMeter((transfer.done.toDouble() / total).toFloat(), Modifier.padding(start = 48.dp, end = 10.dp, top = 9.dp), height = 4.dp)
    }
}
