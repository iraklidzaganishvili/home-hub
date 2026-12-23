package com.ikohub.ui.kit

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * home hub's one design system (12-21 overhaul): every tab takes its sizes, shapes, colours and motion from here.
 * The look is the Claude tab's (warm near-black, one peach accent, soft 20 dp groups with inset hairlines), spread to
 * the whole app. Rules: the accent marks what can be pressed or is selected, never decoration; colour carries state
 * only through [HubTone]; no borders on cards (the fill separates them); one primary button per screen.
 */
internal object HubSpace {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    /** Left and right edge of every screen. */
    val gutter = 16.dp
    /** Between two sections of a list. */
    val section = 28.dp
    /** Smallest touch box of anything tappable. */
    val touch = 48.dp
}

internal object HubShape {
    /** Inline code, tiny tags. */
    val small = RoundedCornerShape(6.dp)
    /** Wells inside a card: thumbnails, code, fields, icon tiles. */
    val well = RoundedCornerShape(12.dp)
    /** Cards, groups, sheets' inner cards. */
    val card = RoundedCornerShape(20.dp)
    val pill = RoundedCornerShape(50)
}

/**
 * Motion. Everything that moves uses these: a spring for what follows a finger or changes place, a short fade for what
 * only appears. Nothing bounces more than once and nothing takes over 350 ms.
 */
internal object HubMotion {
    val easeOut = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** Position and size: a card sliding into the gap a neighbour left, a row opening. */
    fun <T> move(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.86f, stiffness = 420f)

    /** A small thing answering a touch: press scale, a selected chip, a toggle. */
    fun <T> snap(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium)

    /** Content appearing or a colour changing. */
    fun <T> fade(): FiniteAnimationSpec<T> = tween(180, easing = easeOut)
    fun <T> fadeOut(): FiniteAnimationSpec<T> = tween(120, easing = easeOut)

    /** A meter or number moving to its new value. */
    fun <T> value(): FiniteAnimationSpec<T> = tween(600, easing = easeOut)
}

/**
 * Put on the root of EVERY lazy list item (with a stable key): it fades in and out, and its neighbours glide into the
 * new place instead of jumping. This is what makes a card list feel smooth.
 */
internal fun LazyItemScope.hubItem(modifier: Modifier = Modifier): Modifier = modifier.animateItem(
    fadeInSpec = HubMotion.fade(), placementSpec = HubMotion.move<IntOffset>(), fadeOutSpec = HubMotion.fadeOut())

/** State colours: the only way colour means something. */
internal enum class HubTone { Neutral, Accent, Good, Warn, Bad, Info }

internal val HubTone.color: Color
    @Composable @ReadOnlyComposable get() = when (this) {
        HubTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        HubTone.Accent -> MaterialTheme.colorScheme.primary
        HubTone.Good -> Color(0xFF7FD69A)
        HubTone.Warn -> Color(0xFFFFD27A)
        HubTone.Bad -> MaterialTheme.colorScheme.error
        HubTone.Info -> MaterialTheme.colorScheme.tertiary
    }

/** The soft fill behind text or an icon in [color]. */
internal val HubTone.well: Color
    @Composable @ReadOnlyComposable get() = if (this == HubTone.Neutral) MaterialTheme.colorScheme.surfaceContainerHighest
        else color.copy(alpha = 0.14f)

/** Extra text styles beside Material's roles. */
internal object HubType {
    /** The big number of a screen, such as a machine's CPU. */
    val hero = TextStyle(fontSize = 44.sp, lineHeight = 48.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.2).sp,
        fontFeatureSettings = "tnum")
    /** A number inside a tile. */
    val figure = TextStyle(fontSize = 22.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum")
    /** Times, sizes, counts: digits that keep their width while they tick. */
    val meta = TextStyle(fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
}

/** Material's roles, tightened for a phone. Set once in the app's MaterialTheme. */
internal val HubTypography: Typography = Typography().run {
    copy(
        headlineMedium = headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
        headlineSmall = headlineSmall.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        titleLarge = titleLarge.copy(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = titleMedium.copy(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = bodyLarge.copy(fontSize = 15.5.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 12.5.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        labelMedium = labelMedium.copy(fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
    )
}
