package com.ikohub

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ikohub.agenda.AgendaTab
import com.ikohub.claude.CBoxTermTarget
import com.ikohub.claude.ClaudeBoxScreen
import com.ikohub.machines.MachinesScreen
import com.ikohub.mail.MailScreen
import com.ikohub.term.TermTarget
import com.ikohub.term.TerminalPane
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.LocalHubShell
import kotlin.math.roundToInt

/** What the frame hands every tab. [foreground] is false while something covers the tab (Settings, remote control). */
@Immutable
internal class TabArgs(
    val config: HubConfig,
    val foreground: Boolean,
    val files: FilesModel,
)

/**
 * The tabs, left to right: THIS is the one list. A new tab = one entry here (name, icon, screen); the bar, the
 * transitions and the kept state follow. [scrollsUp]: tapping the selected tab again takes its list to the top (not for
 * Claude, whose list is a chat).
 */
internal enum class HubTab(val label: String, val icon: Glyphs, val scrollsUp: Boolean = true, val screen: @Composable (TabArgs) -> Unit) {
    Agenda("Agenda", Glyphs.Calendar, screen = { AgendaTab(it.config, it.foreground) }),
    Mail("Mail", Glyphs.Mail, screen = { MailScreen(it.config, it.foreground) }),
    Files("Files", Glyphs.Folder, screen = { FilesScreen(it.config, it.files, it.foreground) }),
    Machines("Machines", Glyphs.Server, screen = { MachinesScreen(it.config, it.foreground) }),
    Claude("Claude", Glyphs.Terminal, scrollsUp = false, screen = { ClaudeTab(it) }),
}

/** The tab a cold start opens. */
internal val StartTab = HubTab.Agenda

@Composable
private fun ClaudeTab(args: TabArgs) {
    val api = remember(args.config) { HubApi(args.config) }
    ClaudeBoxScreen(args.config, args.foreground, onSettings = LocalHubShell.current.openSettings) { target, modifier ->
        TerminalPane(target.toTermTarget(), api, modifier)
    }
}

private fun CBoxTermTarget.toTermTarget(): TermTarget = when (this) {
    is CBoxTermTarget.Session -> TermTarget.Session(sessionId)
}

// ---------------------------------------------------------------- the tabs' content

/** Tapping the selected tab again: the bar calls [again], [HubTabHost] takes the tab's list to the top. */
@Stable
internal class TabReselect {
    var count by mutableIntStateOf(0)
        private set
    fun again() { count++ }
}

/**
 * The selected tab. Only that one is composed, so hidden tabs neither poll nor draw; what they saved (scroll position,
 * open folder, filter) comes back with them. Switching fades the old one out, then the new one in.
 */
@Composable
internal fun HubTabHost(selected: HubTab, reselect: TabReselect, modifier: Modifier = Modifier, content: @Composable (HubTab) -> Unit) {
    val saved = rememberSaveableStateHolder()
    val view = LocalView.current
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(reselect.count) {
        if (reselect.count == 0 || !selected.scrollsUp) return@LaunchedEffect
        val top = (view as? ViewRootForTest)?.semanticsOwner?.unmergedRootSemanticsNode?.let(::scrolledList)
            ?.config?.getOrNull(SemanticsActions.ScrollToIndex)?.action
        try {
            if (top != null) {
                alpha.animateTo(0f, tween(FadeOutMs, easing = HubMotion.easeOut))
                top(0)
            }
        } finally {
            // Also when a second tap cancelled the first halfway: the tab must never stay invisible.
            alpha.animateTo(1f, HubMotion.fade())
        }
    }
    AnimatedContent(selected, modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value }, transitionSpec = {
        fadeIn(tween(170, delayMillis = FadeOutMs, easing = HubMotion.easeOut)) togetherWith
            fadeOut(tween(FadeOutMs, easing = HubMotion.easeOut)) using null
    }, label = "tab") { tab ->
        saved.SaveableStateProvider(tab.name) { content(tab) }
    }
}

private const val FadeOutMs = 70

/**
 * The first vertical list under [node] that is scrolled away from its top, found the way TalkBack finds it: so no tab
 * has to hand its list state to the frame.
 */
private fun scrolledList(node: SemanticsNode): SemanticsNode? {
    val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
    if (range != null && !range.reverseScrolling && range.value() > 0f && SemanticsActions.ScrollToIndex in node.config) return node
    return node.children.firstNotNullOfOrNull(::scrolledList)
}

// ---------------------------------------------------------------- the bar

/**
 * The bottom bar: 58 dp (Material's is 80), a soft pill that glides to the selected icon, names always shown. All names
 * share one size, the largest up to 11 sp at which the longest fits its slot, so six tabs fit a 360 dp phone at any
 * font size. On a phone held sideways the name stands beside the icon and the bar is 44 dp.
 */
@Composable
internal fun <T> HubBar(tabs: List<T>, selected: T, label: (T) -> String, icon: (T) -> Glyphs, modifier: Modifier = Modifier, onSelect: (T) -> Unit) {
    val sideways = LocalConfiguration.current.screenHeightDp < 480
    val style = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widest = remember(tabs, style, density) { tabs.maxOf { measurer.measure(label(it), style, softWrap = false, maxLines = 1).size.width } }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val slot = maxWidth / tabs.size
        val room = with(density) { (slot - if (sideways) 44.dp else 6.dp).toPx() }
        val fit = (room / widest).coerceAtMost(1f)
        val names = if (fit < 1f) style.copy(fontSize = style.fontSize * fit) else style
        val pill = if (sideways) slot - 8.dp else min(52.dp, slot - 6.dp)
        val x = animateFloatAsState(tabs.indexOf(selected).coerceAtLeast(0).toFloat(), HubMotion.move(), label = "tabPill")
        Box(Modifier.offset { IntOffset(((x.value + 0.5f) * slot.toPx() - pill.toPx() / 2).roundToInt(), (if (sideways) 6.dp else 7.dp).roundToPx()) }
            .size(pill, if (sideways) 32.dp else 28.dp).clip(HubShape.pill).background(MaterialTheme.colorScheme.primaryContainer))
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            tabs.forEach { tab -> key(tab) { BarTab(label(tab), icon(tab), tab == selected, slot, sideways, names) { onSelect(tab) } } }
        }
    }
}

private fun min(a: Dp, b: Dp) = if (a < b) a else b

@Composable
private fun BarTab(label: String, icon: Glyphs, on: Boolean, width: Dp, sideways: Boolean, style: androidx.compose.ui.text.TextStyle, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val glyph by animateColorAsState(if (on) c.onPrimaryContainer else c.onSurfaceVariant, HubMotion.fade(), label = "tabIcon")
    val ink by animateColorAsState(if (on) (if (sideways) c.onPrimaryContainer else c.primary) else c.onSurfaceVariant, HubMotion.fade(), label = "tabName")
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) 0.9f else 1f, HubMotion.snap(), label = "tabPress")
    val tap = Modifier.width(width).selectable(on, source, indication = null, role = Role.Tab, onClick = onClick)
        .graphicsLayer { scaleX = scale.value; scaleY = scale.value }
    if (sideways) Row(tap.height(44.dp), Arrangement.Center, Alignment.CenterVertically) {
        Glyph(icon, glyph, 19.dp)
        Spacer(Modifier.width(7.dp))
        Text(label, color = ink, style = style, maxLines = 1, softWrap = false)
    } else Column(tap.heightIn(min = 58.dp).padding(top = 7.dp, bottom = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.height(28.dp), contentAlignment = Alignment.Center) { Glyph(icon, glyph, 21.dp) }
        Spacer(Modifier.height(3.dp))
        Text(label, color = ink, style = style, maxLines = 1, softWrap = false)
    }
}

// ---------------------------------------------------------------- remote control

/** System bars and the camera hole: what the frame keeps clear of. */
internal val hubInsets: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** The PC's remote control over the whole app. It keeps clear of the system bars itself, and hides them when held sideways. */
@Composable
internal fun RemoteHost(config: HubConfig, foreground: Boolean, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        ControlScreen(config, foreground, LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
    }
}
