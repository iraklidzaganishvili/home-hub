package com.ikohub.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Small line icons drawn as vectors, so they look the same on every phone.
 * Text glyphs like "↩", "✓" or "▸" are missing from Roboto: Android falls back to other fonts
 * (↩ even to the colour emoji), so they came out at odd sizes, off-centre or as emoji.
 * All icons sit on a 24×24 grid with a 2-unit stroke, like Material icons.
 */
internal enum class HubIcon(val label: String) {
    Check("Done"), Back("Sent back"), Alert("Alert"), Play("Running"), Dot("Info"),
    Hash("Slack"), Pay("Pay"), ChevronRight("Open"), ArrowUp("Send"), ArrowDown("Receive");

    val vector: ImageVector by lazy { build(this) }
}

@Composable
internal fun HubIconView(icon: HubIcon, tint: Color, size: Dp, modifier: Modifier = Modifier,
    description: String? = null) {
    Icon(icon.vector, description, modifier.size(size), tint = tint)
}

private fun build(icon: HubIcon): ImageVector = ImageVector.Builder(icon.name, 24.dp, 24.dp, 24f, 24f).apply {
    fun line(block: PathBuilder.() -> Unit) = path(stroke = SolidColor(Color.Black), strokeLineWidth = 2.2f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block)
    fun fill(block: PathBuilder.() -> Unit) = path(fill = SolidColor(Color.Black), pathBuilder = block)
    when (icon) {
        HubIcon.Check -> line { moveTo(5f, 12.5f); lineTo(10f, 17.5f); lineTo(19f, 7f) }
        HubIcon.Back -> line {
            moveTo(9f, 6f); lineTo(4.5f, 10.5f); lineTo(9f, 15f)
            moveTo(4.5f, 10.5f); horizontalLineTo(14f)
            arcTo(5f, 5f, 0f, false, true, 14f, 20.5f); horizontalLineTo(11f)
        }
        HubIcon.Alert -> {
            line { moveTo(12f, 5f); verticalLineTo(13.5f) }
            fill { moveTo(12f, 17f); arcTo(1.6f, 1.6f, 0f, true, true, 12f, 20.2f); arcTo(1.6f, 1.6f, 0f, true, true, 12f, 17f); close() }
        }
        HubIcon.Play -> fill { moveTo(8.5f, 6f); lineTo(18f, 12f); lineTo(8.5f, 18f); close() }
        HubIcon.Dot -> fill { moveTo(12f, 9f); arcTo(3f, 3f, 0f, true, true, 12f, 15f); arcTo(3f, 3f, 0f, true, true, 12f, 9f); close() }
        HubIcon.Hash -> line {
            moveTo(10f, 4.5f); lineTo(8.5f, 19.5f); moveTo(15.5f, 4.5f); lineTo(14f, 19.5f)
            moveTo(5f, 9.5f); horizontalLineTo(19.5f); moveTo(4.5f, 14.5f); horizontalLineTo(19f)
        }
        HubIcon.Pay -> line {
            // A banknote with a coin in the middle.
            moveTo(4f, 6.5f); horizontalLineTo(20f); verticalLineTo(17.5f); horizontalLineTo(4f); close()
            moveTo(12f, 9.5f); arcTo(2.5f, 2.5f, 0f, true, true, 12f, 14.5f); arcTo(2.5f, 2.5f, 0f, true, true, 12f, 9.5f)
        }
        HubIcon.ChevronRight -> line { moveTo(9.5f, 6f); lineTo(15.5f, 12f); lineTo(9.5f, 18f) }
        HubIcon.ArrowUp -> line { moveTo(12f, 19f); verticalLineTo(5.5f); moveTo(6.5f, 11f); lineTo(12f, 5.5f); lineTo(17.5f, 11f) }
        HubIcon.ArrowDown -> line { moveTo(12f, 5f); verticalLineTo(18.5f); moveTo(6.5f, 13f); lineTo(12f, 18.5f); lineTo(17.5f, 13f) }
    }
}.build()
