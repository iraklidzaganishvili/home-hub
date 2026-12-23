package com.ikohub.mail

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.ui.HubRefreshGate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** How far back "Needs you" reads by itself, so a due date set weeks ago is not missed. Labels are few: a page or two. */
private const val LOOK_BACK_DAYS = 60L

/** One list (a chip, or a search under a chip): its mail, its scroll place and its folds. */
@Stable
internal class MailView(private val source: MailSource, val filter: MailFilter, val words: String, private val clock: () -> Instant) {
    var page by mutableStateOf<MailPage?>(null); private set
    var entries by mutableStateOf<List<MailEntry>>(emptyList()); private set
    /** The newest mail could not be read; what is on screen is from [loadedAt]. */
    var problem by mutableStateOf<String?>(null); private set
    /** The next older page could not be read. */
    var olderProblem by mutableStateOf(false); private set
    var loadedAt by mutableStateOf<Instant?>(null); private set
    var unfolded by mutableStateOf(emptySet<String>()); private set
    val list = LazyListState()
    val triage get() = filter == MailFilter.Important && words.isEmpty()
    private var builtFor: LocalDate? = null

    val gate = HubRefreshGate {
        attempt { source.page(filter, words) }
            .onSuccess { loadedAt = clock(); problem = null; olderProblem = false; show(refreshed(page, it)) }
            .onFailure { problem = mailProblem(it); page?.let(::show) }
    }

    private fun show(next: MailPage) {
        val today = clock().atZone(ZoneId.systemDefault()).toLocalDate()
        val same = page?.let { it.items == next.items && it.next == next.next } == true && builtFor == today
        page = next
        if (!same) build(today)
    }

    private fun build(today: LocalDate) {
        val page = page ?: return
        builtFor = today
        entries = when {
            words.isNotEmpty() -> foundEntries(page, clock())
            triage -> triageEntries(page, clock(), unfolded)
            else -> dayEntries(page, clock(), unfolded)
        }
    }

    fun toggle(fold: String) {
        unfolded = if (fold in unfolded) unfolded - fold else unfolded + fold
        build(builtFor ?: return)
    }

    /** True when the next older page should come now. Reads the list's layout: call it from derived state or an effect. */
    fun wantsOlder(): Boolean {
        val page = page ?: return false
        if (page.next == null || problem != null || olderProblem) return false
        if (triage && EARLIER !in unfolded) return page.items.lastOrNull()?.let { it.at > clock().minusSeconds(LOOK_BACK_DAYS * 86_400) } == true
        val layout = list.layoutInfo
        return layout.totalItemsCount > 1 && (layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - 10
    }

    suspend fun older() {
        val next = page?.next ?: return
        attempt { source.page(filter, words, next) }
            .onSuccess { older -> page?.takeIf { it.next == next }?.let { show(appended(it, older)) } }
            .onFailure { olderProblem = true }
    }

    fun retryOlder() { olderProblem = false }
}

/** An email opened before: its text and the blocks made of it. */
internal class MailOpened(val text: MailText, val blocks: List<MailBlock>)

/** Every list of the tab. Kept while the app lives, so coming back to Mail or to a chip shows it at once. */
@Stable
internal class MailViews(val source: MailSource, val clock: () -> Instant = Instant::now) {
    private val chips = MailFilter.entries.associateWith { MailView(source, it, "", clock) }
    private var search: MailView? = null
    val read = HashMap<Long, MailOpened>()
    /** Moves with every refresh: only the texts that name a time read it. */
    var tick by mutableIntStateOf(0)

    fun of(filter: MailFilter, words: String): MailView {
        if (words.isBlank()) return chips.getValue(filter)
        return search?.takeIf { it.filter == filter && it.words == words } ?: MailView(source, filter, words, clock).also { search = it }
    }

    fun find(id: Long): MailItem? = (listOfNotNull(search) + chips.values).firstNotNullOfOrNull { view -> view.page?.items?.firstOrNull { it.id == id } }

    /** How many emails need him, from what is loaded; null until the "Needs you" list has been read once. */
    fun needs(shown: MailView): Int? {
        val known = chips.getValue(MailFilter.Important).page ?: return null
        val today = clock().atZone(ZoneId.systemDefault()).toLocalDate()
        // The list on screen is the fresher one: its labels win.
        return (shown.page?.items.orEmpty() + known.items).distinctBy(MailItem::id).count { it.needsYou(today) }
    }

    /** How many new emails have no label yet, from the newest page of All. */
    fun unsorted(): Int {
        val today = clock().atZone(ZoneId.systemDefault()).toLocalDate()
        return chips.getValue(MailFilter.All).page?.items.orEmpty().count { it.unsorted(today) }
    }

    /** The newest mail of [view]; with "Needs you" also All's, which holds what is not labelled yet. */
    suspend fun reload(view: MailView) = coroutineScope {
        if (view.triage) launch { chips.getValue(MailFilter.All).gate.reload() }
        view.gate.reload()
    }

    companion object {
        private var kept: Pair<HubConfig, MailViews>? = null
        fun of(config: HubConfig): MailViews =
            kept?.takeIf { it.first == config }?.second ?: MailViews(MailApi(config)).also { kept = config to it }
    }
}
