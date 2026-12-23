package com.ikohub.machines

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.*
import kotlin.math.roundToInt

/** A whole number that glides to its new value; only this text recomposes, and only when the digit changes. */
@Composable
internal fun Figure(value: Int, unit: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurface) {
    val shown = animateFloatAsState(value.toFloat(), HubMotion.value(), label = "figure")
    val text by remember(unit) { derivedStateOf { "${shown.value.roundToInt()}$unit" } }
    Text(text, modifier, style = style, color = color, maxLines = 1)
}

/** Written numbers stay the text's colour until they matter. */
@Composable
internal fun MeterView.ink(): Color = if (tone == HubTone.Neutral) MaterialTheme.colorScheme.onSurface else tone.color

private fun Modifier.meterLabel(m: MeterView) = clearAndSetSemantics {
    contentDescription = "${m.label} ${m.value}${if (m.unit == "%") " percent" else " degrees"}"
}

/** The PC's numbers: a big figure over its bar, three abreast. */
@Composable
internal fun BigMeters(meters: List<MeterView>, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(HubSpace.l)) {
        meters.forEach { m ->
            Column(Modifier.weight(1f).meterLabel(m)) {
                Text(m.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Figure(m.value, m.unit, HubType.figure, Modifier.padding(top = 2.dp), m.ink())
                HubMeter(m.share, Modifier.padding(top = 8.dp), m.tone, 4.dp)
            }
        }
    }
}

/** A server's numbers: one short line each over a thin bar. */
@Composable
internal fun SmallMeters(meters: List<MeterView>, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(HubSpace.m)) {
        meters.forEach { m ->
            Column(Modifier.weight(1f).meterLabel(m)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Figure(m.value, m.unit, HubType.meta, color = m.ink())
                }
                HubMeter(m.share, Modifier.padding(top = 6.dp), m.tone, 4.dp)
            }
        }
    }
}

/**
 * The last minutes of one number, newest at the right edge. Time is the x axis, so a pause in polling is a gap, and a
 * new sample slides in with the whole line. [top] is the value at the upper edge.
 */
@Composable
internal fun Sparkline(samples: List<Sample>, modifier: Modifier = Modifier, tone: HubTone = HubTone.Neutral, top: Float = 1f) {
    // Float keeps seconds exact only near zero: count from the first sample seen.
    val base = remember { samples.firstOrNull()?.t ?: 0L }
    val last = samples.lastOrNull()
    val end = animateFloatAsState(((last?.t ?: base) - base).toFloat(), HubMotion.value(), label = "sparkEnd")
    val span = animateFloatAsState(((last?.t ?: base) - (samples.firstOrNull()?.t ?: base)).toFloat()
        .coerceIn(60f, MachinesStore.HistoryS.toFloat()), HubMotion.value(), label = "sparkSpan")
    val ceiling = animateFloatAsState(top, HubMotion.value(), label = "sparkTop")
    val head = animateFloatAsState(last?.v ?: 0f, HubMotion.value(), label = "sparkHead")
    val line = if (tone == HubTone.Neutral) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f) else tone.color
    val dot = if (tone == HubTone.Neutral) MaterialTheme.colorScheme.onSurface else tone.color
    Canvas(modifier.clipToBounds()) {
        if (last == null) return@Canvas
        val r = 2.5.dp.toPx()
        val w = size.width - r
        fun x(t: Long) = w - (end.value - (t - base)) * w / span.value
        fun y(v: Float) = size.height - r - (v / ceiling.value.coerceAtLeast(1e-6f)).coerceIn(0f, 1f) * (size.height - 2 * r)
        val path = Path()
        var before: Sample? = null
        samples.forEach { s ->
            if (before == null || s.t - before!!.t > 30) path.moveTo(x(s.t), y(s.v)) else path.lineTo(x(s.t), y(s.v))
            before = s
        }
        drawPath(path, line, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(dot, r, Offset(x(last.t).coerceAtMost(w), y(head.value)))
    }
}

/** The top of a screen one step in: back, its name, one quiet line, its actions. */
@Composable
internal fun BackHeader(title: String, subtitle: String, back: String, onBack: () -> Unit, tone: HubTone = HubTone.Neutral,
    actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        HubIconButton(Glyphs.ArrowLeft, back, onClick = onBack)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (tone != HubTone.Neutral) { HubDot(tone, size = 7.dp); Spacer(Modifier.width(7.dp)) }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        actions()
    }
}

/** The kit's grouped row without its 60 dp: for long lists of short facts. */
@Composable
internal fun SlimRow(place: RowPlace, modifier: Modifier = Modifier, inset: Boolean = false, onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    val rule = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val hair = place == RowPlace.Middle || place == RowPlace.Last
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(place.top, place.top, place.bottom, place.bottom))
        .background(MaterialTheme.colorScheme.surfaceContainer)
        .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }
        .drawBehind { if (hair) drawLine(rule, Offset((if (inset) 34.dp else 16.dp).toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f) }
        .heightIn(min = 44.dp).padding(horizontal = HubSpace.l, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}
