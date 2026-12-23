package com.ikohub.machines

import androidx.compose.runtime.Immutable
import com.ikohub.HubConfig
import com.ikohub.PcSide
import org.json.JSONObject

// System updates: `GET /api/updates` on the PC's agent (Arch only) and on the laptop's own small one. The program on
// the machine decides everything (what waits, whether it needs a restart, when to notify); the app shows it and passes on
// what is pressed. Times are epoch seconds.

internal const val PcId = "pc"
internal const val LaptopId = "laptop"

@Immutable internal data class Pack(val name: String, val old: String, val new: String)
@Immutable internal data class SecurityFix(val name: String, val severity: String?)
/** Arch news that asks for steps by hand; [url] null = nothing a browser can open. */
@Immutable internal data class ArchNews(val title: String, val url: String?)
@Immutable internal data class UpdateNotice(val id: String, val title: String, val body: String)
/** A Claude chat at work on the machine right now. */
@Immutable internal data class WorkingChat(val title: String, val onPhone: Boolean)

internal enum class RunState { Running, Restarting, Ok, Failed }

@Immutable internal data class UpdateRun(val state: RunState, val phase: String?, val restart: Boolean, val startedAt: Long, val count: Int,
    val error: String?)

@Immutable internal data class UpdateStatus(
    val checkedAt: Long?,
    val checkError: String?,
    val lastUpgradeAt: Long?,
    val count: Int,
    val packages: List<Pack>,
    val aur: List<Pack>,
    val held: List<Pack>,
    val restartNeeded: Boolean,
    val restartFor: List<String>,
    /** Installed already, only the restart is missing. */
    val restartPending: Boolean,
    val security: List<SecurityFix>,
    val news: List<ArchNews>,
    val notice: UpdateNotice?,
    val run: UpdateRun?,
    val working: List<WorkingChat>,
)

private fun JSONObject.time(field: String) = long(field)?.takeIf { it > 0 }

/** One row per name: the names are the keys of a list. */
private fun JSONObject.packs(field: String) = optJSONArray(field).objects().mapNotNull { p ->
    p.str("name")?.let { Pack(it, p.str("old").orEmpty(), p.str("new").orEmpty()) }
}.distinctBy(Pack::name)

/** Fields that are missing read as "nothing there", but an answer that doesn't say what waits is no status at all. */
internal fun parseUpdates(raw: String): UpdateStatus {
    val json = JSONObject(raw)
    val packages = json.packs("packages")
    val count = json.long("count")?.toInt()?.coerceAtLeast(0) ?: packages.size.takeIf { json.optJSONArray("packages") != null }
    requireNotNull(count) { "Not an updates status." }
    return UpdateStatus(
        checkedAt = json.time("checked_at"),
        checkError = json.str("check_error"),
        lastUpgradeAt = json.time("last_upgrade_at"),
        count = count,
        packages = packages,
        aur = json.packs("aur"),
        held = json.packs("held"),
        restartNeeded = json.optBoolean("restart_needed"),
        restartFor = json.optJSONArray("restart_for")?.let { a -> (0 until a.length()).mapNotNull { i -> (a.opt(i) as? String)?.takeIf(String::isNotBlank) } }.orEmpty(),
        restartPending = json.optBoolean("restart_pending"),
        security = json.optJSONArray("security").objects().mapNotNull { s -> s.str("name")?.let { SecurityFix(it, s.str("severity")) } },
        news = json.optJSONArray("news").objects().mapNotNull { n ->
            n.str("title")?.let { t -> ArchNews(t, n.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }) }
        },
        notice = json.optJSONObject("notice")?.let { n ->
            n.str("id")?.let { id -> n.str("title")?.let { UpdateNotice(id, it, n.str("body").orEmpty()) } }
        },
        run = json.optJSONObject("run")?.let { r ->
            val state = when (r.str("state")) {
                "running" -> RunState.Running
                "restarting" -> RunState.Restarting
                "ok" -> RunState.Ok
                "failed" -> RunState.Failed
                else -> return@let null
            }
            UpdateRun(state, r.str("phase"), r.optBoolean("restart"), r.long("started_at") ?: 0, r.long("count")?.toInt() ?: 0, r.str("error"))
        },
        working = json.optJSONArray("working").objects().map { WorkingChat(it.str("title") ?: "A chat without a name", it.str("where") == "phone") },
    )
}

/**
 * Where [id]'s updates are asked, or null when it has none. The PC has them only while the booted side's agent lists
 * "updates": an agent that lists nothing is an old one and Windows never has them, so [PcSide.has] is the wrong question.
 */
internal fun updatesBase(id: String, config: HubConfig, side: PcSide?): String? = when (id) {
    LaptopId -> config.laptop.takeIf(String::isNotBlank)
    PcId -> side?.takeIf { it.url == config.pc && it.os != "Windows" && it.lists("updates") }?.url
    else -> null
}

/** Every machine with updates and where to ask, the PC first. */
internal fun updatesBases(config: HubConfig, side: PcSide?): Map<String, String> =
    listOf(PcId, LaptopId).mapNotNull { id -> updatesBase(id, config, side)?.let { id to it } }.toMap()

// ---------------------------------------------------------------- how it looks

/** The one thing the button does, as it stands on it. */
internal enum class UpdateStep(val label: String, val restarts: Boolean) {
    UpdateAndRestart("Update and restart", true), Update("Update", false), Restart("Restart", true)
}

/** What goes on right now: [since] is when it began. */
@Immutable internal data class RunLine(val text: String, val since: Long?, val note: String? = null, val stuck: Boolean = false)

/** One machine's updates in words. Times stay moments, worded against the screen's clock where they are drawn. */
@Immutable internal data class UpdatesView(
    val id: String,
    /** It answers now; else all of this is what it said at [seenAt] (null = it never answered). */
    val live: Boolean,
    val seenAt: Long?,
    val trouble: Trouble?,
    /** "140 updates waiting"; null = it never said. */
    val waiting: String? = null,
    val updatedAt: Long? = null,
    val checkedAt: Long? = null,
    val run: RunLine? = null,
    val restarting: Boolean = false,
    val failed: String? = null,
    /** Why the last look for updates went wrong. */
    val checkError: String? = null,
    val security: String? = null,
    /** AUR packages, held ones: facts with nothing to press. */
    val quiet: List<String> = emptyList(),
    val news: List<ArchNews> = emptyList(),
    val packages: List<Pack> = emptyList(),
    val aur: List<Pack> = emptyList(),
    val count: Int = 0,
    val step: UpdateStep? = null,
    val restartFor: List<String> = emptyList(),
    val working: List<WorkingChat> = emptyList(),
    val checking: Boolean = false,
    /** How the last press went, when it went wrong. */
    val message: String? = null,
) {
    val name get() = if (id == LaptopId) "the laptop" else "the PC"
}

private fun many(n: Int, one: String, more: String = one + "s") = if (n == 1) "1 $one" else "$n $more"

/** "a", "a and b", "a, b, c and 4 more". */
internal fun listed(names: List<String>, most: Int = 3): String = when {
    names.size > most -> names.take(most).joinToString(", ") + " and ${names.size - most} more"
    names.size < 2 -> names.joinToString()
    else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
}

private fun waiting(s: UpdateStatus) = when {
    s.count > 0 -> many(s.count, "update") + " waiting"
    s.restartPending -> "Installed, needs a restart"
    s.checkError != null -> "Couldn't check for updates"
    s.checkedAt == null -> "Not checked yet"
    else -> "Up to date"
}

private fun runLine(id: String, m: MachineUpdates, now: Long): RunLine? {
    val run = m.status?.run
    val updates = run?.count?.takeIf { it > 0 }?.let { many(it, "update") } ?: "updates"
    return when (m.going(now)) {
        Going.No -> null
        Going.Starting -> RunLine("Starting", m.pressed?.at)
        Going.Running -> RunLine(when (run?.phase) {
            "downloading" -> "Downloading $updates"
            "installing" -> "Installing $updates"
            "checking" -> "Checking that all went well"
            else -> "Updating"
        }, run?.startedAt?.takeIf { it > 0 }, "It isn't answering right now. The update goes on by itself.".takeIf { m.silent(now) })
        Going.Restarting -> RunLine("Restarting", m.restartAt,
            if (run?.state == RunState.Restarting) "It is silent for a minute or two. That's normal."
            else "It went silent, so it is most likely restarting. That takes a minute or two.")
        // A laptop that stays away after its restart was closed: nothing to look into.
        Going.NotBack -> if (id == LaptopId) null
            else if (m.silent(now)) RunLine("Not back since the restart", m.restartAt, "Have a look at its screen.", stuck = true)
            else RunLine("The restart takes very long", m.restartAt, "Have a look at its screen.", stuck = true)
    }
}

internal fun updatesView(id: String, m: MachineUpdates, now: Long): UpdatesView {
    val live = m.status != null && !m.silent(now)
    val s = m.status ?: return UpdatesView(id, live = false, seenAt = null, trouble = m.trouble, checking = m.checking, message = m.message)
    val going = m.going(now)
    val place = if (id == LaptopId) "the laptop" else "the PC"
    return UpdatesView(
        id = id, live = live, seenAt = m.seenAt, trouble = m.trouble,
        waiting = waiting(s), updatedAt = s.lastUpgradeAt, checkedAt = s.checkedAt,
        run = runLine(id, m, now), restarting = going == Going.Restarting,
        failed = s.run?.takeIf { it.state == RunState.Failed && going == Going.No }?.let { it.error ?: "The last update didn't work." },
        checkError = s.checkError,
        security = s.security.takeIf { it.isNotEmpty() }?.let { fixes ->
            (if (fixes.size == 1) "Security fix: " else "Security fixes: ") + listed(fixes.map { f -> f.name + f.severity?.let { " (${it.lowercase()})" }.orEmpty() })
        },
        quiet = listOfNotNull(
            "The last update still needs a restart".takeIf { s.restartPending && s.count > 0 },
            s.aur.size.takeIf { it > 0 }?.let { many(it, "AUR package") + ", install at $place" },
            s.held.size.takeIf { it > 0 }?.let { many(it, "package") + " held back" }),
        news = s.news, packages = s.packages, aur = s.aur, count = s.count,
        step = when {
            !live || going != Going.No -> null
            s.count > 0 -> if (s.restartNeeded) UpdateStep.UpdateAndRestart else UpdateStep.Update
            s.restartPending -> UpdateStep.Restart
            else -> null
        },
        restartFor = s.restartFor, working = s.working, checking = m.checking, message = m.message,
    )
}

@Immutable internal data class UpdatesUi(val pc: UpdatesView? = null, val laptop: UpdatesView? = null) {
    fun of(id: String) = when (id) { PcId -> pc; LaptopId -> laptop; else -> null }
}

/** [ids]: the machines that have updates now. */
internal fun updatesUi(s: UpdatesSnapshot, ids: Set<String>): UpdatesUi {
    fun view(id: String) = if (id in ids) updatesView(id, s.of(id), s.now) else null
    return UpdatesUi(view(PcId), view(LaptopId))
}

/** The laptop's own line. Silent is how a laptop usually is: said quietly, never as something wrong. */
internal fun laptopLine(v: UpdatesView, now: Long): String = when {
    v.restarting -> "Restarting"
    v.live -> "On"
    v.trouble == null -> "Checking…"
    v.trouble == Trouble.Refused -> "Answers, but not to this app"
    v.trouble == Trouble.Broken -> "Answers, but can't say what waits"
    else -> "Asleep or closed" + v.seenAt?.let { ", last seen ${formatAgo(now - it)}" }.orEmpty()
}

/** The laptop in full is its updates and nothing else. */
internal fun laptopDetail(v: UpdatesView, line: String) = DetailView(LaptopId, "laptop", line, v.live, emptyList(), emptyList(), emptyList(), emptyList(),
    null, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null, if (v.live) com.ikohub.ui.kit.HubTone.Good else com.ikohub.ui.kit.HubTone.Neutral)

/** "40 s", then "3 min": how long something has been going. */
internal fun soFar(seconds: Long) = if (seconds < 60) "${seconds.coerceAtLeast(0)} s" else formatSpan(seconds)

/** "Updated 11 days ago · 140 updates waiting", or what goes on right now: a machine's updates on one line. */
internal fun updatesLine(v: UpdatesView, now: Long): String? = when {
    v.run != null -> listOfNotNull(v.run.text, v.run.since?.let { soFar(now - it) }).joinToString(", ")
    v.failed != null -> "The last update didn't work"
    v.waiting == null -> "Couldn't read its updates".takeIf { v.trouble != null && v.trouble != Trouble.Silent }
    else -> listOfNotNull(v.updatedAt?.let { "Updated ${formatAgo(now - it)}" }, v.waiting).joinToString(" · ")
}

/** What the confirm sheet says will happen. */
internal fun confirmText(v: UpdatesView): String {
    val installs = "This installs ${many(v.count, "update")}"
    val why = v.restartFor.takeIf { it.isNotEmpty() }?.let { "${listed(it)} ${if (it.size == 1) "needs" else "need"} the restart." }
    return when (v.step) {
        UpdateStep.UpdateAndRestart -> "$installs, then restarts ${v.name}. ${why ?: "They need the restart."} Everything open on it closes."
        UpdateStep.Update -> "$installs. No restart needed."
        UpdateStep.Restart -> "The updates are installed, only the restart is missing. Everything open on ${v.name} closes."
        null -> ""
    }
}
