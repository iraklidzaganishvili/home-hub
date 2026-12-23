package com.ikohub.agenda

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.ikohub.ui.kit.*
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.filterNotNull

/**
 * The days beside today: one week, or the month it turns into. [shown]: a day of the week or month in view; [day]: the one
 * whose list is under it, null for the normal list, which is today's.
 */
@Composable
internal fun AgendaStrip(marks: AgendaMarks, shown: LocalDate, day: LocalDate?, month: Boolean, onShown: (LocalDate) -> Unit, onDay: (LocalDate) -> Unit,
    onToday: () -> Unit) {
    // The pages are counted from today.
    key(marks.today) {
        AnimatedContent(month, Modifier.fillMaxWidth(), transitionSpec = {
            fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) using SizeTransform { _, _ -> HubMotion.move() }
        }, contentAlignment = Alignment.TopCenter, label = "calendar") {
            if (it) MonthGrid(marks, shown, day, onShown, onDay, onToday) else WeekStrip(marks, shown, day, onShown, onDay, onToday)
        }
    }
}

@Composable
private fun WeekStrip(marks: AgendaMarks, shown: LocalDate, day: LocalDate?, onShown: (LocalDate) -> Unit, onDay: (LocalDate) -> Unit, onToday: () -> Unit) {
    val first = marks.first.monday()
    fun page(of: LocalDate) = (ChronoUnit.DAYS.between(first, of) / 7).toInt()
    val pager = rememberPages(page(shown), page(marks.last) + 1) { first.plusWeeks(it.toLong()).let { on -> onShown(marks.standIn(on, on.plusDays(6), day)) } }
    Column {
        HorizontalPager(pager, Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) { index ->
            Row(Modifier.fillMaxWidth().padding(start = HubSpace.m, end = HubSpace.m, bottom = HubSpace.s)) {
                repeat(7) { DayCell(marks, first.plusDays(index * 7L + it), day, onDay, Modifier.weight(1f).heightIn(min = 58.dp), named = true) }
            }
        }
        // Under the strip, so the days stay where the finger is.
        AnimatedVisibility(shown.monday() != marks.today.monday(), enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
            exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
            val monday = first.plusWeeks(pager.currentPage.toLong())
            TitleLine(weekText(monday), away = true, onToday, marks.repeatsNote(monday, monday.plusDays(6)))
        }
        HubRule()
    }
}

private val DayRow = 48.dp

@Composable
private fun MonthGrid(marks: AgendaMarks, shown: LocalDate, day: LocalDate?, onShown: (LocalDate) -> Unit, onDay: (LocalDate) -> Unit, onToday: () -> Unit) {
    val first = marks.first.withDayOfMonth(1)
    fun page(of: LocalDate) = ChronoUnit.MONTHS.between(first, of.withDayOfMonth(1)).toInt()
    fun month(page: Int) = first.plusMonths(page.toLong())
    fun lastDay(month: LocalDate) = month.plusMonths(1).minusDays(1)
    val pager = rememberPages(page(shown), page(marks.last) + 1) { onShown(marks.standIn(month(it), lastDay(month(it)), day)) }
    val now = month(pager.currentPage)
    Column {
        TitleLine(monthText(now), away = page(shown) != page(marks.today), onToday)
        Row(Modifier.fillMaxWidth().padding(horizontal = HubSpace.m).padding(bottom = 2.dp).clearAndSetSemantics {}) {
            repeat(7) {
                Text(weekdayText(first.monday().plusDays(it.toLong())), Modifier.weight(1f).wrapContentWidth(), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
            }
        }
        HorizontalPager(pager, Modifier.fillMaxWidth().clipToBounds().weeksHigh(pager) { weeksOf(month(it)) }, verticalAlignment = Alignment.Top) { index ->
            val start = month(index)
            Column(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).padding(horizontal = HubSpace.m)) {
                repeat(weeksOf(start)) { week ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(7) {
                            val on = start.monday().plusDays(week * 7L + it)
                            if (on.month == start.month) DayCell(marks, on, day, onDay, Modifier.weight(1f).height(DayRow).padding(1.dp), named = false)
                            else Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        val note = marks.repeatsNote(now, lastDay(now))
        AnimatedVisibility(note != null, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
            exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
            // Keeps its words while it leaves.
            val said = remember { arrayOf(note) }
            if (note != null) said[0] = note
            Note(said[0].orEmpty(), Modifier.padding(horizontal = HubSpace.gutter + 4.dp).padding(top = 2.dp))
        }
        Spacer(Modifier.height(HubSpace.s))
        HubRule()
    }
}

/** The month [start] begins takes this many rows, Monday first. */
private fun weeksOf(start: LocalDate) = (start.dayOfWeek.value - 1 + YearMonth.from(start).lengthOfMonth() + 6) / 7

/** Months have 4 to 6 weeks: the height follows the finger from one to the next, so the list below never jumps. */
private fun Modifier.weeksHigh(pager: PagerState, weeks: (Int) -> Int) = layout { grid, limits ->
    val at = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, pager.pageCount - 1f)
    val from = at.toInt()
    val rows = lerp(weeks(from).toFloat(), weeks(minOf(from + 1, pager.pageCount - 1)).toFloat(), at - from)
    val height = (rows * DayRow.roundToPx()).toInt().coerceIn(limits.minHeight, limits.maxHeight)
    val placed = grid.measure(limits.copy(minHeight = height, maxHeight = height))
    layout(placed.width, height) { placed.place(0, 0) }
}

/** Pages that stand at [page], also when that changes; [onPage] says where a swipe ended. */
@Composable
private fun rememberPages(page: Int, count: Int, onPage: (Int) -> Unit): PagerState {
    // Not saved: what is shown is, and a saved page would argue with it.
    val pager = remember { PagerState(page) { count } }
    val wanted by rememberUpdatedState(page)
    val tell by rememberUpdatedState(onPage)
    LaunchedEffect(pager, page) { if (pager.currentPage != page) pager.animateScrollToPage(page) }
    LaunchedEffect(pager) { snapshotFlow { pager.currentPage.takeUnless { pager.isScrollInProgress } }.filterNotNull().collect { if (it != wanted) tell(it) } }
    return pager
}

/** Which month is in view, and the way back to today once that is not in it. */
@Composable
private fun TitleLine(title: String, away: Boolean, onToday: () -> Unit, note: String? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = HubSpace.gutter + 4.dp, end = HubSpace.s), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (note != null) Note(note, Modifier.padding(bottom = 6.dp))
        }
        AnimatedVisibility(away, enter = fadeIn(HubMotion.fade()), exit = fadeOut(HubMotion.fadeOut())) { HubTextButton("Today", onClick = onToday) }
    }
}

@Composable
private fun Note(text: String, modifier: Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** One day. Filled: its list is the one below. Today has a ring while that is another. [named]: with its weekday, for the strip. */
@Composable
private fun DayCell(marks: AgendaMarks, on: LocalDate, day: LocalDate?, onDay: (LocalDate) -> Unit, modifier: Modifier, named: Boolean) {
    val c = MaterialTheme.colorScheme
    val today = on == marks.today
    val filled = on == (day ?: marks.today)
    // Outside of what the server sends a day would only look free.
    val known = on in marks.first..marks.last
    val mark = marks.days[on]
    val fill by animateColorAsState(if (filled) c.primaryContainer else c.primaryContainer.copy(alpha = 0f), HubMotion.fade(), label = "day")
    val ink = if (filled) c.onPrimaryContainer else if (today) c.primary else c.onSurface
    val dots = listOfNotNull(HubTone.Info.color.takeIf { mark != null && mark.events > 0 }, c.primary.takeIf { mark != null && mark.todos > 0 },
        HubTone.Bad.color.takeIf { mark?.urgent == true })
    Column(modifier.clip(HubShape.well).background(fill).then(if (today && !filled) Modifier.border(1.5.dp, c.primary, HubShape.well) else Modifier)
        .selectable(filled, known, Role.Button) { onDay(on) }.semantics { contentDescription = mark.spoken(on, marks.today) }
        .alpha(if (known) 1f else 0.38f).padding(vertical = if (named) 6.dp else 0.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        if (named) Text(weekdayText(on), Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelSmall,
            color = if (filled) c.onPrimaryContainer else c.onSurfaceVariant, maxLines = 1, softWrap = false)
        Text("${on.dayOfMonth}", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (today || filled) FontWeight.Bold else FontWeight.Medium, color = ink, maxLines = 1, softWrap = false)
        // Always there, so all numbers stand on one line.
        Box(Modifier.padding(top = 2.dp).size(DotStep * 3, 5.dp).drawBehind {
            val step = DotStep.toPx()
            dots.forEachIndexed { index, color -> drawCircle(color, size.height / 2, Offset(size.width / 2 + (index - (dots.size - 1) / 2f) * step, size.height / 2)) }
        })
    }
}

private val DotStep: Dp = 8.dp
