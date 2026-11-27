package com.ikohub.control

import android.graphics.Bitmap
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

private val Ink = Color.Black
private val Paper = Color.White
private val Busy = Color(0xFF2F8CE8)

// Glyphs are drawn in PC pixels around the hotspot (0, 0), shaped like the standard Windows cursors.
private val arrow by lazy {
    Path().apply {
        moveTo(0f, 0f); lineTo(0f, 16.5f); lineTo(4f, 12.8f); lineTo(6.8f, ArrowHeight - .5f)
        lineTo(9.4f, 17.6f); lineTo(6.7f, 11.6f); lineTo(11.8f, 11.6f); close()
    }
}

private val hand by lazy {
    Path().apply {
        fun pill(left: Float, top: Float, right: Float, bottom: Float, r: Float) =
            addRoundRect(RoundRect(left, top, right, bottom, CornerRadius(r)))
        pill(-1.6f, 0f, 1.6f, 11f, 1.6f) // index finger, hotspot at its tip
        pill(1.4f, 5f, 4.4f, 11f, 1.5f)
        pill(4.2f, 6f, 7.2f, 11.5f, 1.5f)
        pill(7f, 7f, 9.8f, 12f, 1.4f)
        pill(-4.8f, 9f, 9.8f, 19f, 3f) // palm
        pill(-6.5f, 9.5f, -2.5f, 14.5f, 1.8f) // thumb
    }
}

/** A double-headed arrow along x, ±10 px around the hotspot. */
private val doubleArrow by lazy {
    Path().apply {
        moveTo(-10f, 0f); lineTo(-5.5f, -4.5f); lineTo(-5.5f, -1.6f); lineTo(5.5f, -1.6f); lineTo(5.5f, -4.5f)
        lineTo(10f, 0f); lineTo(5.5f, 4.5f); lineTo(5.5f, 1.6f); lineTo(-5.5f, 1.6f); lineTo(-5.5f, 4.5f); close()
    }
}

/**
 * Draws [cursor] with its hotspot at ([x], [y]) on the canvas, [unit] canvas pixels per glyph pixel (see
 * [cursorScale]): an app's own cursor as its picture, a standard one as its glyph.
 */
internal fun DrawScope.drawRemoteCursor(cursor: RemoteCursor, x: Float, y: Float, unit: Float) {
    val image = cursor.image
    if (cursor.shape != CursorShape.Other || image == null) return drawCursor(cursor.shape, x, y, unit)
    val bitmap = image.bitmap ?: Bitmap.createBitmap(image.argb, image.width, image.height, Bitmap.Config.ARGB_8888)
        .asImageBitmap().also { image.bitmap = it }
    // The picture is cursor.size PC pixels wide; unit is per glyph pixel of a 32 px cursor.
    val px = cursorPictureScale(unit, cursor.size)
    drawImage(bitmap, dstOffset = IntOffset((x - image.hotX * px).roundToInt(), (y - image.hotY * px).roundToInt()),
        dstSize = IntSize((image.width * px).roundToInt().coerceAtLeast(1), (image.height * px).roundToInt().coerceAtLeast(1)))
}

/** Draws [shape] with its hotspot at ([x], [y]) on the canvas, [unit] canvas pixels per PC pixel. */
internal fun DrawScope.drawCursor(shape: CursorShape, x: Float, y: Float, unit: Float) {
    translate(x, y) {
        scale(unit, unit, pivot = Offset.Zero) {
            when (shape) {
                // An app's own cursor whose picture did not come (an older agent, or too big): the arrow.
                CursorShape.Arrow, CursorShape.Help, CursorShape.Other -> outlined(arrow)
                CursorShape.Hand -> outlined(hand)
                CursorShape.IBeam -> beam(listOf(Offset(0f, -8f) to Offset(0f, 8f),
                    Offset(-3f, -8.5f) to Offset(3f, -8.5f), Offset(-3f, 8.5f) to Offset(3f, 8.5f)))
                CursorShape.Cross -> beam(listOf(Offset(-10f, 0f) to Offset(10f, 0f), Offset(0f, -10f) to Offset(0f, 10f)))
                CursorShape.SizeWE -> outlined(doubleArrow)
                CursorShape.SizeNS -> rotate(90f, pivot = Offset.Zero) { outlined(doubleArrow) }
                CursorShape.SizeNWSE -> rotate(45f, pivot = Offset.Zero) { outlined(doubleArrow) }
                CursorShape.SizeNESW -> rotate(-45f, pivot = Offset.Zero) { outlined(doubleArrow) }
                CursorShape.SizeAll -> {
                    // Both outlines first, then both fills, so the crossing shows no inner lines.
                    drawPath(doubleArrow, Ink, style = Stroke(2f, join = StrokeJoin.Round))
                    rotate(90f, pivot = Offset.Zero) { drawPath(doubleArrow, Ink, style = Stroke(2f, join = StrokeJoin.Round)) }
                    drawPath(doubleArrow, Paper)
                    rotate(90f, pivot = Offset.Zero) { drawPath(doubleArrow, Paper) }
                }
                CursorShape.Wait -> ring(Offset.Zero, 7f)
                CursorShape.Working -> {
                    outlined(arrow)
                    ring(Offset(13f, 16f), 4.5f)
                }
                CursorShape.No -> {
                    drawCircle(Paper, 8f, Offset.Zero, style = Stroke(4.5f))
                    drawLine(Paper, Offset(-5.7f, -5.7f), Offset(5.7f, 5.7f), 4.5f)
                    drawCircle(Ink, 8f, Offset.Zero, style = Stroke(2.5f))
                    drawLine(Ink, Offset(-5.7f, -5.7f), Offset(5.7f, 5.7f), 2.5f)
                }
            }
        }
    }
}

/** White body with a 1 px black edge (the stroke's inner half is covered by the fill). */
private fun DrawScope.outlined(path: Path) {
    drawPath(path, Ink, style = Stroke(2f, join = StrokeJoin.Round))
    drawPath(path, Paper)
}

/** Thin black lines with a white halo, readable on light and dark windows (like Windows' inverted I-beam). */
private fun DrawScope.beam(lines: List<Pair<Offset, Offset>>) {
    lines.forEach { (from, to) -> drawLine(Paper, from, to, 3f, StrokeCap.Round) }
    lines.forEach { (from, to) -> drawLine(Ink, from, to, 1.2f, StrokeCap.Round) }
}

private fun DrawScope.ring(center: Offset, radius: Float) {
    drawCircle(Ink, radius, center, style = Stroke(radius * .55f))
    drawCircle(Busy, radius, center, style = Stroke(radius * .35f))
}
