package com.ikohub.ui

import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape

/**
 * Press highlights that match what is drawn (the user 12-03: "the background color change is square while the chat is
 * rounded", "bigger than the tabs themselves"). A key whose touch box (48 dp) is bigger than what it draws (a 32 dp
 * pill, a 40 dp circle) takes the touch with `clickable(interactionSource = press, indication = null)` and the drawn
 * shape shows the press with [pressShape]. A key that IS its shape just clips before its clickable.
 */
@Composable
internal fun rememberPress(): MutableInteractionSource = remember { MutableInteractionSource() }

/** The press ripple of [press], drawn inside [shape] only. Put it before the shape's background. */
internal fun Modifier.pressShape(press: InteractionSource, shape: Shape): Modifier = clip(shape).indication(press, ripple())
