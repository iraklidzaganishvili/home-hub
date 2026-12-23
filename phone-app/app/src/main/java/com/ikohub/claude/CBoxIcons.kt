package com.ikohub.claude

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ikohub.ui.pressShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The Claude box's icons, drawn on a 24-unit grid instead of typed as Unicode symbols: the text faces have no
 * `↵ ■ ⋮ ✕ ⎇`, so the phone fell back to other fonts (wrong sizes, or tofu). One stroke weight, one set of sizes
 * ([CBoxIconSize]) for the whole screen.
 */
internal enum class CBoxIcon {
    Attach, Send, Stop, Plus, More, Close, Terminal, Agents, ChevronRight, ChevronDown, File,
    /** ⋯ (horizontal): the screen header's menu, like the reference app's. [More] is the vertical ⋮ of a session. */
    Ellipsis,
    /** A clock with a back arrow: History. */
    History,
    /** A window: Show on PC. */
    Window,
    ChevronLeft,
    /** R2 footer keys: two sheets (Copy), three linked nodes (Share), a tick (Copied). */
    Copy, Share, Check,
    /** A padlock: a PC chat that is read-only on the phone. */
    Lock,
    /** R3 2.4: a circular arrow (the screen card's Refresh) and a picture (the attach menu's Photos & videos). */
    Refresh, Photo,
    /** A clipboard: the attach menu's Paste. */
    Paste,
}

/** The three icon sizes of the Claude screen: inline (tabs, rows), key (status line, tab row), composer. */
internal object CBoxIconSize {
    val inline = 14.dp
    val key = 18.dp
    val composer = 20.dp
}

/** One icon, [size] square, in [tint]. Decorative (the key around it carries the TalkBack label). */
@Composable
internal fun CBoxGlyph(icon: CBoxIcon, tint: Color, size: Dp = CBoxIconSize.key, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) { drawIcon(icon, tint) }
}

/**
 * A round icon key: [diameter] drawn, at least 44 dp to touch. [fill] = the circle's colour (Transparent = bare
 * icon). [onLongClick] adds a long-press (the send key's "new line").
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CBoxRoundKey(
    icon: CBoxIcon,
    description: String,
    tint: Color,
    fill: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    diameter: Dp = 40.dp,
    iconSize: Dp = CBoxIconSize.composer,
    onLongClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    // 12-03: the press shows on the drawn circle, not on the square touch box around it.
    val press = com.ikohub.ui.rememberPress()
    Box(modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
        .semantics { contentDescription = description; if (!enabled) disabled() }
        .combinedClickable(interactionSource = press, indication = null, enabled = enabled || onLongClick != null, role = Role.Button,
            onLongClickLabel = onLongClickLabel, onLongClick = onLongClick, onClick = { if (enabled) onClick() }),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(diameter).pressShape(press, CircleShape).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            CBoxGlyph(icon, tint, iconSize)
        }
    }
}

private val ATTACH: Path = PathParser().parsePathString(
    "M16.5 6v11.5c0 2.21-1.79 4-4 4s-4-1.79-4-4V5c0-1.38 1.12-2.5 2.5-2.5s2.5 1.12 2.5 2.5v10.5c0 .55-.45 1-1 1" +
        "s-1-.45-1-1V6H10v9.5c0 1.38 1.12 2.5 2.5 2.5s2.5-1.12 2.5-2.5V5c0-2.21-1.79-4-4-4S7 2.79 7 5v12.5" +
        "c0 3.04 2.46 5.5 5.5 5.5s5.5-2.46 5.5-5.5V6h-1.5z").toPath()

private fun DrawScope.drawIcon(icon: CBoxIcon, tint: Color) {
    val u = size.minDimension / 24f
    val stroke = Stroke(width = 2f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(x: Float, y: Float) = Offset(x * u, y * u)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
        drawLine(tint, p(x1, y1), p(x2, y2), strokeWidth = stroke.width, cap = StrokeCap.Round)
    fun path(vararg pts: Pair<Float, Float>, close: Boolean = false, fill: Boolean = false) {
        val path = Path().apply {
            pts.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x * u, y * u) else lineTo(x * u, y * u) }
            if (close) close()
        }
        if (fill) drawPath(path, tint) else drawPath(path, tint, style = stroke)
    }
    when (icon) {
        CBoxIcon.Send -> { line(12f, 19f, 12f, 5f); path(6f to 11f, 12f to 5f, 18f to 11f) }
        CBoxIcon.Stop -> drawRoundRect(tint, topLeft = p(6.5f, 6.5f), size = Size(11f * u, 11f * u),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f * u))
        CBoxIcon.Plus -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
        CBoxIcon.Close -> { line(6.5f, 6.5f, 17.5f, 17.5f); line(17.5f, 6.5f, 6.5f, 17.5f) }
        CBoxIcon.More -> for (y in listOf(5.5f, 12f, 18.5f)) drawCircle(tint, 1.9f * u, p(12f, y))
        CBoxIcon.ChevronRight -> path(9.5f to 6f, 15.5f to 12f, 9.5f to 18f)
        CBoxIcon.ChevronDown -> path(6f to 9.5f, 12f to 15.5f, 18f to 9.5f)
        CBoxIcon.ChevronLeft -> path(14.5f to 6f, 8.5f to 12f, 14.5f to 18f)
        CBoxIcon.Ellipsis -> for (x in listOf(5.5f, 12f, 18.5f)) drawCircle(tint, 1.9f * u, p(x, 12f))
        CBoxIcon.History -> {
            // A clock face open on the left, with the arrow tip of "going back" and the two hands.
            drawArc(tint, startAngle = 200f, sweepAngle = 300f, useCenter = false, topLeft = p(4f, 4f), size = Size(16f * u, 16f * u),
                style = stroke)
            path(2.8f to 8.6f, 4.6f to 11.6f, 7.6f to 9.8f)
            path(12f to 8f, 12f to 12f, 14.8f to 14f)
        }
        CBoxIcon.Window -> {
            drawRoundRect(tint, topLeft = p(3f, 5f), size = Size(18f * u, 14f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u), style = stroke)
            line(3f, 9f, 21f, 9f)
        }
        CBoxIcon.Terminal -> {
            drawRoundRect(tint, topLeft = p(3f, 4.5f), size = Size(18f * u, 15f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u), style = stroke)
            path(7f to 9.5f, 10f to 12f, 7f to 14.5f)
            line(12f, 15f, 16.5f, 15f)
        }
        CBoxIcon.Agents -> {
            // A parent node with two children: the sub-agent tree.
            drawCircle(tint, 2.4f * u, p(6f, 6f), style = stroke)
            drawCircle(tint, 2.4f * u, p(18f, 12f), style = stroke)
            drawCircle(tint, 2.4f * u, p(18f, 19f), style = stroke)
            path(6f to 8.4f, 6f to 19f, 15.6f to 19f)
            line(6f, 12f, 15.6f, 12f)
        }
        // Material's attach_file outline (Apache 2.0), tilted like the reference app's paperclip.
        CBoxIcon.Attach -> rotate(45f) { scale(u, u, pivot = Offset.Zero) { drawPath(ATTACH, tint) } }
        CBoxIcon.File -> {
            path(6f to 3.5f, 14f to 3.5f, 18.5f to 8f, 18.5f to 20.5f, 6f to 20.5f, close = true)
            path(14f to 3.5f, 14f to 8f, 18.5f to 8f)
        }
        CBoxIcon.Copy -> {
            drawRoundRect(tint, topLeft = p(8.5f, 8.5f), size = Size(11.5f * u, 11.5f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f * u), style = stroke)
            path(15.5f to 5.5f, 15.5f to 4f, 4f to 4f, 4f to 15.5f, 5.5f to 15.5f)
        }
        CBoxIcon.Share -> {
            drawCircle(tint, 2.4f * u, p(17.5f, 5.5f), style = stroke)
            drawCircle(tint, 2.4f * u, p(6.5f, 12f), style = stroke)
            drawCircle(tint, 2.4f * u, p(17.5f, 18.5f), style = stroke)
            line(8.6f, 10.8f, 15.4f, 6.7f)
            line(8.6f, 13.2f, 15.4f, 17.3f)
        }
        CBoxIcon.Check -> path(5f to 12.5f, 10f to 17.5f, 19f to 7f)
        CBoxIcon.Lock -> {
            drawRoundRect(tint, topLeft = p(5f, 10.5f), size = Size(14f * u, 10f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f * u))
            drawArc(tint, startAngle = 180f, sweepAngle = 180f, useCenter = false, topLeft = p(8f, 4f), size = Size(8f * u, 9f * u),
                style = stroke)
            line(8f, 8.5f, 8f, 10.5f); line(16f, 8.5f, 16f, 10.5f)
        }
        CBoxIcon.Refresh -> {
            // A ring open at the top right, its arrow head pointing on round.
            drawArc(tint, startAngle = -60f, sweepAngle = 300f, useCenter = false, topLeft = p(4.5f, 4.5f), size = Size(15f * u, 15f * u),
                style = stroke)
            path(14.5f to 3.2f, 18.6f to 5.6f, 15.6f to 9.2f)
        }
        CBoxIcon.Photo -> {
            drawRoundRect(tint, topLeft = p(3f, 4.5f), size = Size(18f * u, 15f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.5f * u), style = stroke)
            drawCircle(tint, 1.8f * u, p(8.5f, 9.5f))
            path(3.5f to 17f, 9f to 12.5f, 13f to 16f, 16f to 13.5f, 20.5f to 17.5f)
        }
        CBoxIcon.Paste -> {
            path(8.5f to 5f, 5.5f to 5f, 5.5f to 20.5f, 18.5f to 20.5f, 18.5f to 5f, 15.5f to 5f)
            drawRoundRect(tint, topLeft = p(8.5f, 3f), size = Size(7f * u, 4f * u),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.2f * u), style = stroke)
        }
    }
}
