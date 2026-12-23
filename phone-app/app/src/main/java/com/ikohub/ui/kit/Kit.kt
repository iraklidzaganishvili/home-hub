package com.ikohub.ui.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * What a screen may ask of the app around it. MainActivity provides the real one. [openRemote] shows the PC's remote
 * control full screen (no bottom bar) and [closeRemote] goes back to where it was opened.
 */
internal class HubShell(val openSettings: () -> Unit = {}, val openRemote: () -> Unit = {}, val closeRemote: () -> Unit = {})
internal val LocalHubShell = staticCompositionLocalOf { HubShell() }

// ---------------------------------------------------------------- press

/** A tap target that also gives a little under the finger. For cards, tiles and buttons; rows use [HubRow]. */
internal fun Modifier.hubPress(shape: Shape, enabled: Boolean = true, role: Role? = Role.Button, label: String? = null,
    onClick: () -> Unit): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed && enabled) 0.97f else 1f, HubMotion.snap(), label = "press")
    graphicsLayer { scaleX = scale.value; scaleY = scale.value }.clip(shape)
        .clickable(source, ripple(), enabled, label, role, onClick)
}

// ---------------------------------------------------------------- header and sections

/**
 * The top of every tab: its name large, one live line under it, actions on the right and always the settings gear.
 * It is the first thing of the screen (above the list, not in it), so the title stays while the list scrolls.
 */
@Composable
internal fun HubHeader(title: String, modifier: Modifier = Modifier, subtitle: String? = null, tone: HubTone = HubTone.Neutral,
    live: Boolean = false, settings: Boolean = true, actions: @Composable RowScope.() -> Unit = {}) {
    val shell = LocalHubShell.current
    Row(modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = HubSpace.gutter + 4.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Row(verticalAlignment = Alignment.CenterVertically) {
                if (tone != HubTone.Neutral || live) { HubDot(tone, live = live); Spacer(Modifier.width(7.dp)) }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        actions()
        if (settings) HubIconButton(Glyphs.Settings, "Settings", onClick = shell.openSettings)
    }
}

/** A section's title inside a list, with an optional count and one text action. */
@Composable
internal fun HubSection(title: String, modifier: Modifier = Modifier, count: Int? = null, action: String? = null, onAction: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(start = 4.dp).heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
        if (count != null) Text("  $count", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        if (action != null) HubTextButton(action, onClick = onAction)
    }
}

// ---------------------------------------------------------------- cards and rows

/** True inside a [HubCard] or [HubGroup]: a part whose own fill is the card's colour takes the ground's instead. */
private val LocalOnCard = compositionLocalOf { false }

/** One surface. [onClick] makes the whole card a button. Never put a card in a card: use [HubWell]. */
@Composable
internal fun HubCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surfaceContainer,
    padding: Dp = HubSpace.l, content: @Composable ColumnScope.() -> Unit) {
    val base = modifier.fillMaxWidth().let { if (onClick != null) it.hubPress(HubShape.card, onClick = onClick) else it.clip(HubShape.card) }
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, LocalOnCard provides true) {
        Column(base.background(color).padding(padding), content = content)
    }
}

/** A recessed area inside a card: a chart, a preview, an error's detail. */
@Composable
internal fun HubWell(modifier: Modifier = Modifier, padding: Dp = HubSpace.m, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(HubShape.well).background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f)).padding(padding),
        content = content)
}

/** Where a row stands in its group: a lazy list draws one continuous card out of separate items. */
internal enum class RowPlace(val top: Dp, val bottom: Dp) {
    Only(20.dp, 20.dp), First(20.dp, 0.dp), Middle(0.dp, 0.dp), Last(0.dp, 20.dp);

    companion object {
        fun of(index: Int, count: Int) = when {
            count <= 1 -> Only
            index == 0 -> First
            index == count - 1 -> Last
            else -> Middle
        }
    }
}

/** A group row's corners, gliding when its place changes (its neighbour came or left). Read while drawing, never in composition. */
@Stable
internal class PlaceShape(private val top: State<Dp>, private val bottom: State<Dp>) : Shape {
    /** 1 when a row stands above this one in the group: it draws the hairline between them. */
    val joined get() = 1f - (top.value / RowPlace.Only.top).coerceIn(0f, 1f)
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) = with(density) {
        // The spring may pass zero, and a negative corner is an error.
        val t = CornerRadius(top.value.toPx().coerceAtLeast(0f))
        val b = CornerRadius(bottom.value.toPx().coerceAtLeast(0f))
        Outline.Rounded(RoundRect(0f, 0f, size.width, size.height, t, t, b, b))
    }
}

@Composable
internal fun rememberPlaceShape(place: RowPlace): PlaceShape {
    val top = animateDpAsState(place.top, HubMotion.move(), label = "top")
    val bottom = animateDpAsState(place.bottom, HubMotion.move(), label = "bottom")
    return remember { PlaceShape(top, bottom) }
}

/**
 * The app's list row: leading (an icon tile, a thumbnail, a dot), a title, an optional second line, and a trailing slot.
 * In a lazy list give each row its [place] so the rows read as one group with inset hairlines; outside one, wrap the
 * rows in [HubGroup] and leave [place] at Middle.
 */
@Composable
internal fun HubRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    place: RowPlace = RowPlace.Middle,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    titleWeight: FontWeight = FontWeight.Medium,
    titleLines: Int = 1,
    subtitleLines: Int = 1,
    container: Color = MaterialTheme.colorScheme.surfaceContainer,
) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(place.top, place.top, place.bottom, place.bottom)
    val rule = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val hair = place == RowPlace.Middle || place == RowPlace.Last
    val inset = if (leading != null) 64.dp else HubSpace.l
    Row(modifier.fillMaxWidth().clip(shape).background(container)
        .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }
        .drawBehind { if (hair) drawLine(rule, androidx.compose.ui.geometry.Offset(inset.toPx(), 0f),
            androidx.compose.ui.geometry.Offset(size.width - 16.dp.toPx(), 0f), 1f) }
        .heightIn(min = 60.dp).padding(horizontal = HubSpace.l, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) { Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { leading() }; Spacer(Modifier.width(HubSpace.m)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = titleWeight, color = titleColor, maxLines = titleLines,
                overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) Text(subtitle, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall,
                color = subtitleColor, maxLines = subtitleLines, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) { Spacer(Modifier.width(HubSpace.s)); trailing() }
    }
}

/** A fixed set of rows as one card (settings, details). For long or changing lists use lazy items with [RowPlace]. */
@Composable
internal fun HubGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(LocalOnCard provides true) {
        Column(modifier.fillMaxWidth().clip(HubShape.card).background(MaterialTheme.colorScheme.surfaceContainer), content = content)
    }
}

@Composable
internal fun HubRule(modifier: Modifier = Modifier) =
    HorizontalDivider(modifier, thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

/** The rounded square behind a row's icon. */
@Composable
internal fun HubTile(icon: Glyphs, tone: HubTone = HubTone.Neutral, size: Dp = 36.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(HubShape.well).background(tone.well), contentAlignment = Alignment.Center) {
        Glyph(icon, tone.color, size * 0.52f)
    }
}

// ---------------------------------------------------------------- small parts

/** A state dot; [live] breathes (something runs right now). */
@Composable
internal fun HubDot(tone: HubTone, modifier: Modifier = Modifier, size: Dp = 8.dp, live: Boolean = false) {
    val color = tone.color
    if (!live) { Box(modifier.size(size).clip(CircleShape).background(color)); return }
    val alpha = rememberInfiniteTransition(label = "live").animateFloat(1f, 0.35f,
        infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "live")
    Box(modifier.size(size).graphicsLayer { this.alpha = alpha.value }.clip(CircleShape).background(color))
}

/** A short state word: "needs you", "running", "3 new". */
@Composable
internal fun HubPill(text: String, tone: HubTone = HubTone.Neutral, modifier: Modifier = Modifier, icon: Glyphs? = null) {
    Row(modifier.clip(HubShape.pill).background(tone.well).padding(horizontal = 9.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Glyph(icon, tone.color, 12.dp); Spacer(Modifier.width(4.dp)) }
        Text(text, style = MaterialTheme.typography.labelMedium, color = tone.color, maxLines = 1)
    }
}

/** A bar from 0 to 1 that glides to its new value. */
@Composable
internal fun HubMeter(value: Float, modifier: Modifier = Modifier, tone: HubTone = HubTone.Accent, height: Dp = 6.dp) {
    val shown = animateFloatAsState(value.coerceIn(0f, 1f), HubMotion.value(), label = "meter")
    val fill = tone.color
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(modifier.fillMaxWidth().height(height).clip(CircleShape).background(track).drawBehind {
        drawRoundRect(fill, size = size.copy(width = size.width * shown.value),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2))
    })
}

/** A meter's colour by how full it is: calm until it matters. */
internal fun loadTone(share: Float): HubTone = when { share >= 0.9f -> HubTone.Bad; share >= 0.75f -> HubTone.Warn; else -> HubTone.Accent }

// ---------------------------------------------------------------- buttons and choices

@Composable
internal fun HubIconButton(icon: Glyphs, description: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, filled: Boolean = false, onClick: () -> Unit) {
    Box(modifier.size(HubSpace.touch), contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp).hubPress(CircleShape, enabled, label = description, onClick = onClick)
            .background(if (filled) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent), contentAlignment = Alignment.Center) {
            Glyph(icon, if (enabled) tint else tint.copy(alpha = 0.38f), 21.dp, description = description)
        }
    }
}

internal enum class HubButtonKind { Primary, Tonal, Danger }

@Composable
internal fun HubButton(text: String, modifier: Modifier = Modifier, kind: HubButtonKind = HubButtonKind.Primary, icon: Glyphs? = null,
    enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val (fill, ink) = when (kind) {
        HubButtonKind.Primary -> c.primary to c.onPrimary
        HubButtonKind.Tonal -> c.surfaceContainerHighest to c.onSurface
        HubButtonKind.Danger -> c.errorContainer to c.onErrorContainer
    }
    val on = enabled && !busy
    Row(modifier.heightIn(min = 46.dp).hubPress(HubShape.pill, on, onClick = onClick).background(if (on) fill else fill.copy(alpha = 0.45f))
        .padding(horizontal = 20.dp, vertical = 11.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        val shown = if (on) ink else ink.copy(alpha = 0.6f)
        if (busy) { androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = shown, strokeWidth = 2.dp); Spacer(Modifier.width(9.dp)) }
        else if (icon != null) { Glyph(icon, shown, 18.dp); Spacer(Modifier.width(8.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = shown, maxLines = 1)
    }
}

@Composable
internal fun HubTextButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary, onClick: () -> Unit) {
    Text(text, modifier.clip(HubShape.pill).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 9.dp), style = MaterialTheme.typography.labelLarge,
        color = if (enabled) color else color.copy(alpha = 0.38f), maxLines = 1)
}

/** A filter or a choice that stands alone in a scrolling row. */
@Composable
internal fun HubChip(text: String, selected: Boolean, modifier: Modifier = Modifier, icon: Glyphs? = null, count: Int? = null, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (selected) c.primaryContainer else c.surfaceContainer, HubMotion.fade(), label = "chip")
    val ink by animateColorAsState(if (selected) c.onPrimaryContainer else c.onSurfaceVariant, HubMotion.fade(), label = "chipInk")
    Row(modifier.heightIn(min = 38.dp).hubPress(HubShape.pill, onClick = onClick).background(fill).padding(horizontal = 14.dp, vertical = 8.dp)
        .semantics { this.selected = selected }, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Glyph(icon, ink, 16.dp); Spacer(Modifier.width(7.dp)) }
        Text(text, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
        if (count != null && count > 0) Text("  $count", style = HubType.meta, color = ink.copy(alpha = 0.75f))
    }
}

/** Two to four choices of one thing; the selected fill slides between them. */
@Composable
internal fun <T> HubSegmented(options: List<T>, selected: T, label: (T) -> String, modifier: Modifier = Modifier, icon: ((T) -> Glyphs)? = null,
    onSelect: (T) -> Unit) {
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth().height(44.dp).clip(HubShape.pill).background(if (LocalOnCard.current) c.background else c.surfaceContainer).padding(4.dp)) {
        val each = maxWidth / options.size.coerceAtLeast(1)
        val x by animateDpAsState(each * options.indexOf(selected).coerceAtLeast(0), HubMotion.move(), label = "segment")
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }.width(each).fillMaxHeight().clip(HubShape.pill).background(c.primaryContainer))
        Row(Modifier.fillMaxWidth().fillMaxHeight()) {
            options.forEach { option ->
                val on = option == selected
                val ink by animateColorAsState(if (on) c.onPrimaryContainer else c.onSurfaceVariant, HubMotion.fade(), label = "segmentInk")
                Row(Modifier.width(each).fillMaxHeight().clip(HubShape.pill).selectable(on, role = Role.Tab) { onSelect(option) },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) { Glyph(icon(option), ink, 16.dp); Spacer(Modifier.width(7.dp)) }
                    Text(label(option), style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** The one text field of the app: a filled pill (one line) or well (more lines). */
@Composable
internal fun HubField(value: String, onValue: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, icon: Glyphs? = null,
    enabled: Boolean = true, maxLines: Int = 1, keyboard: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
    actions: KeyboardActions = KeyboardActions.Default, trailing: (@Composable () -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface)
    BasicTextField(value, onValue, modifier.fillMaxWidth(), enabled, textStyle = style, keyboardOptions = keyboard, keyboardActions = actions,
        singleLine = maxLines == 1, maxLines = maxLines, cursorBrush = SolidColor(c.primary)) { field ->
        Row(Modifier.clip(if (maxLines == 1) HubShape.pill else HubShape.card).background(c.surfaceContainerHigh).heightIn(min = 48.dp)
            .padding(start = HubSpace.l, end = if (trailing != null) 4.dp else HubSpace.l), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) { Glyph(icon, c.onSurfaceVariant, 19.dp); Spacer(Modifier.width(10.dp)) }
            Box(Modifier.weight(1f).padding(vertical = 12.dp)) {
                if (value.isEmpty()) Text(placeholder, style = style, color = c.onSurfaceVariant.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
            if (trailing != null) trailing()
        }
    }
}

// ---------------------------------------------------------------- empty, loading, trouble

/** Nothing to show, or it can't be shown: what it is, what to do, at most one button. */
@Composable
internal fun HubEmpty(icon: Glyphs, title: String, modifier: Modifier = Modifier, text: String? = null, tone: HubTone = HubTone.Neutral,
    action: String? = null, onAction: () -> Unit = {}) {
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        HubTile(icon, tone, 52.dp)
        Text(title, Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (text != null) Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) HubButton(action, Modifier.padding(top = 16.dp), HubButtonKind.Tonal, onClick = onAction)
    }
}

/** A problem inside a screen that still works: one line, one way out. */
@Composable
internal fun HubNotice(text: String, modifier: Modifier = Modifier, tone: HubTone = HubTone.Bad, action: String? = null, onAction: () -> Unit = {}) {
    Surface(modifier.fillMaxWidth(), shape = HubShape.card, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.background(tone.well).padding(start = HubSpace.l, end = 6.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(if (tone == HubTone.Bad) Glyphs.Error else Glyphs.Info, tone.color, 19.dp)
            Text(text, Modifier.weight(1f).padding(horizontal = HubSpace.m, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface)
            if (action != null) HubTextButton(action, onClick = onAction)
        }
    }
}

/** A first load: the shape of what is coming, breathing. Never a lone spinner in the middle of a screen. */
@Composable
internal fun HubSkeleton(modifier: Modifier = Modifier, shape: Shape = HubShape.card) {
    val alpha = rememberInfiniteTransition(label = "skeleton").animateFloat(1f, 0.45f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "skeleton")
    Box(modifier.graphicsLayer { this.alpha = alpha.value }.clip(shape).background(MaterialTheme.colorScheme.surfaceContainer))
}
