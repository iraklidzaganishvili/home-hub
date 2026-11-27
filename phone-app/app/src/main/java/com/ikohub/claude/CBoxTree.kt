package com.ikohub.claude

import java.util.Locale

/**
 * Elapsed time for tree nodes, computed on the phone (spec "Clock rule"): every running node, parents included,
 * ticks from its OWN `started`; the server never sends an elapsed value. Finished nodes show `ended - started`.
 * This is what fixes the skin's stuck parent clock.
 */
internal object CBoxClock {
    /** [now] = phone clock (unix s); [skew] = server − phone. */
    fun elapsed(node: CBoxNode, now: Double, skew: Double): Double {
        val end = if (node.isRunning) now + skew else node.ended ?: node.started
        return maxOf(0.0, end - node.started)
    }

    /**
     * False when there is no honest clock: the PC sent no `started` (CBoxJson decodes it as 0.0), or the state is
     * unknown and nothing says when it ended (it may not be running, so it must not tick).
     */
    fun hasStart(node: CBoxNode) = node.started > 0.0 && (node.state != CBoxNode.State.Unknown || node.ended != null)

    /** "22s", "1m02s", "1h05m". */
    fun format(seconds: Double): String {
        val s = maxOf(0.0, seconds).toLong()
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> String.format(Locale.ROOT, "%dm%02ds", s / 60, s % 60)
            else -> String.format(Locale.ROOT, "%dh%02dm", s / 3600, (s % 3600) / 60)
        }
    }

    /** Running, or finished less than [brightFor] seconds ago (then it dims). */
    fun isBright(node: CBoxNode, now: Double, skew: Double, brightFor: Double = 5.0): Boolean {
        if (node.isRunning) return true
        val ended = node.ended ?: return false
        return (now + skew) - ended < brightFor
    }
}

/** Text and colour role of one tree row: `● coder  backend slice · opus/m · 1m02s · 48k`. */
internal object CBoxNodeStyle {
    enum class Dot { Accent, Codex, Agy, Failed, Dim, Unknown }

    fun dot(node: CBoxNode, now: Double, skew: Double): Dot = when {
        node.state == CBoxNode.State.Unknown -> Dot.Unknown
        node.state == CBoxNode.State.Failed -> Dot.Failed
        // 1.8.2 (feedback: "when they're done there should be nothing in there"): no 5 s bright linger, a finished node
        // dims at once.
        !node.isRunning -> Dot.Dim
        node.ai == CBoxNode.AI.Codex -> Dot.Codex
        node.ai == CBoxNode.AI.Agy -> Dot.Agy
        else -> Dot.Accent
    }

    /** `◌` dimmed (finished or stopped), `●` running; `?` only for a state this phone can't read. */
    fun glyph(dot: Dot) = when (dot) { Dot.Dim -> "◌"; Dot.Unknown -> "?"; else -> "●" }

    /** Status word for the details sheet: "running", "done · DONE", "unknown". */
    fun status(node: CBoxNode): String =
        node.state.wire + (node.badge?.takeIf { it.isNotEmpty() && !node.isRunning && !it.equals(node.state.wire, true) }?.let { " · $it" } ?: "")

    /** "opus/m", "opus", "m" or "" (reference app CBoxEffort.meta). */
    fun modelEffort(node: CBoxNode): String = effortMeta(node.model, node.effort)

    /** Short effort like reference app CBoxEffort.short: l, m, h, xh, max (medium and max both start with "m"). */
    fun effortShort(effort: String): String = when (val e = effort.trim().lowercase()) {
        "" -> ""
        "low" -> "l"
        "medium", "med" -> "m"
        "high" -> "h"
        "xhigh" -> "xh"
        "max" -> "max"
        else -> e.take(3)
    }

    fun effortMeta(model: String, effort: String): String {
        val e = effortShort(effort)
        return when {
            model.isEmpty() -> e
            e.isEmpty() -> model
            else -> "$model/$e"
        }
    }

    /** 950 → "950", 48_200 → "48k", 1_250_000 → "1.2M". */
    fun tokens(n: Int): String = when {
        n < 1000 -> "$n"
        n < 1_000_000 -> "${n / 1000}k"
        // Half-even like the iOS client's printf ("1.2M" for 1_250_000).
        else -> java.math.BigDecimal(n).movePointLeft(6).setScale(1, java.math.RoundingMode.HALF_EVEN).toPlainString() + "M"
    }

    /** Detail parts after the type: label, model/e, elapsed, tokens, badge (empty ones skipped). */
    fun parts(node: CBoxNode, now: Double, skew: Double): List<String> = buildList {
        if (node.label.isNotEmpty()) add(node.label)
        modelEffort(node).takeIf(String::isNotEmpty)?.let(::add)
        clock(node, now, skew)?.let(::add)
        node.tokens?.takeIf { it > 0 }?.let { add(tokens(it)) }
        if (!node.isRunning) node.badge?.takeIf(String::isNotEmpty)?.let(::add)
    }

    /**
     * The row's clock (reference app CBoxClock.text): null when the start is unknown (`started` decoded as 0: elapsed would be
     * "since 1970"); "—" for a node that isn't running and has no end (it must neither tick nor freeze at a fake
     * duration); else the elapsed time.
     */
    fun clock(node: CBoxNode, now: Double, skew: Double): String? = when {
        node.started <= 0.0 -> null
        !node.isRunning && (node.ended ?: 0.0) <= 0.0 -> "—"
        else -> CBoxClock.format(CBoxClock.elapsed(node, now, skew))
    }


    fun detail(node: CBoxNode, now: Double, skew: Double) = parts(node, now, skew).joinToString(" · ")
}

/**
 * Flattens nodes into indented rows with `├`/`└` connectors (port of the reference app's UI kit CBoxTreeLayout). Children in stable
 * order (started, id); at most `maxChildren` per parent (roots included), then a "+K more" row. Codex/agy jobs
 * nest under their launching agent simply because the server sets their `parent`.
 */
internal object CBoxTreeLayout {
    sealed interface Kind {
        data class Node(val node: CBoxNode) : Kind
        /** "+K more" under [parent] (null = more roots). */
        data class More(val count: Int, val parent: String?) : Kind
    }

    /**
     * [hasChildren]: the node has children (it gets a collapse toggle); [collapsed]: they are folded away and
     * [hidden] counts every descendant behind the fold.
     */
    data class Row(val kind: Kind, val depth: Int, val prefix: String, val hasChildren: Boolean = false,
                   val collapsed: Boolean = false, val hidden: Int = 0) {
        val id: String get() = when (kind) {
            is Kind.Node -> kind.node.id
            is Kind.More -> "more:${kind.parent.orEmpty()}"
        }
        val node: CBoxNode? get() = (kind as? Kind.Node)?.node
    }

    const val INLINE_MAX = 4

    /** [collapsed]: ids of parents whose subtree is folded (their row stays, with a count). */
    fun rows(nodes: List<CBoxNode>, maxChildren: Int = INLINE_MAX, collapsed: Set<String> = emptySet()): List<Row> {
        val ids = nodes.map { it.id }.toSet()
        val children = HashMap<String, MutableList<CBoxNode>>()
        val roots = mutableListOf<CBoxNode>()
        for (n in nodes) {
            val p = n.parent
            // Unknown or self parent → root, so nothing disappears.
            if (p != null && p != n.id && p in ids) children.getOrPut(p) { mutableListOf() } += n else roots += n
        }
        val order = compareBy<CBoxNode>({ it.started }, { it.id })
        // Every node below [id] (cycle-safe), for a folded parent's count.
        fun descendants(id: String): Int {
            val seenBelow = HashSet<String>()
            fun walk(x: String) { children[x].orEmpty().forEach { if (it.id != id && seenBelow.add(it.id)) walk(it.id) } }
            walk(id)
            return seenBelow.size
        }
        val out = mutableListOf<Row>()
        val seen = HashSet<String>()

        fun emit(list: List<CBoxNode>, parent: String?, depth: Int, lead: String) {
            val sorted = list.sortedWith(order)
            val shown = sorted.take(maxChildren)
            val hidden = sorted.size - shown.size
            shown.forEachIndexed { i, n ->
                if (!seen.add(n.id)) return@forEachIndexed // cycle guard
                val last = i == shown.lastIndex && hidden == 0
                val kids = children[n.id].orEmpty()
                val folded = kids.isNotEmpty() && n.id in collapsed
                out += Row(Kind.Node(n), depth, if (depth == 0) "" else lead + if (last) "└ " else "├ ",
                    hasChildren = kids.isNotEmpty(), collapsed = folded, hidden = if (folded) descendants(n.id) else 0)
                val childLead = if (depth == 0) "" else lead + if (last) "  " else "│ "
                if (!folded) emit(kids, n.id, depth + 1, childLead)
            }
            if (hidden > 0) out += Row(Kind.More(hidden, parent), depth, if (depth == 0) "" else "$lead└ ")
        }
        emit(roots, null, 0, "")
        // Parent cycles have no root: show them from their earliest node so nothing disappears. Nodes hidden
        // behind "+K more" are reachable from a root, so they stay hidden.
        val reachable = HashSet<String>()
        fun mark(id: String) { if (reachable.add(id)) children[id].orEmpty().forEach { mark(it.id) } }
        roots.forEach { mark(it.id) }
        while (true) {
            val left = nodes.filter { it.id !in reachable }.minWithOrNull(order) ?: break
            mark(left.id)
            emit(listOf(left), null, 0, "")
        }
        return out
    }

    /** Nodes drawn under one turn: roots launched by message [turn], plus all their descendants. */
    fun nodes(nodes: List<CBoxNode>, turn: String): List<CBoxNode> = withDescendants(nodes) { it.turn == turn }

    /** Roots whose `turn` matches no known message (plus descendants): drawn at the end so nothing is lost. */
    fun orphans(nodes: List<CBoxNode>, messageIds: Set<String>): List<CBoxNode> =
        withDescendants(nodes) { it.turn == null || it.turn !in messageIds }

    /**
     * Agents not drawn under a loaded turn, split in two: (earlier, orphans). While older messages are still on the
     * PC ([hasMore]), roots whose turn is a message we haven't paged in belong to earlier turns and go on top; the
     * rest (no turn, or every message loaded) stay at the bottom.
     */
    fun split(nodes: List<CBoxNode>, messageIds: Set<String>, hasMore: Boolean): Pair<List<CBoxNode>, List<CBoxNode>> {
        if (!hasMore) return emptyList<CBoxNode>() to orphans(nodes, messageIds)
        val earlier = withDescendants(nodes) { it.turn != null && it.turn !in messageIds }
        val earlierIds = earlier.map { it.id }.toSet()
        val rest = orphans(nodes, messageIds).filter { it.id !in earlierIds }
        return earlier to rest
    }

    /**
     * Inline tree groups (reference app CBoxTreeGroups): roots launched by a turn (plus descendants) under that message;
     * nodes whose turn isn't on screen go after the last message so nothing disappears. While older messages
     * aren't loaded ([olderHidden]), a finished subtree whose turn isn't on screen belongs to that older history: it
     * stays in the tree sheet instead of drawing under the newest message as if it were current. Running subtrees
     * (and turn-less roots) stay.
     */
    data class Groups(val byTurn: Map<String, List<CBoxNode>> = emptyMap(), val orphans: List<CBoxNode> = emptyList())

    fun groups(tree: List<CBoxNode>, messageIds: Set<String>, olderHidden: Boolean = false): Groups {
        if (tree.isEmpty()) return Groups()
        val byTurn = LinkedHashMap<String, List<CBoxNode>>()
        val covered = HashSet<String>()
        for (turn in tree.mapNotNull { it.turn }.toSet()) {
            if (turn !in messageIds) continue
            val nodes = nodes(tree, turn)
            if (nodes.isEmpty()) continue
            byTurn[turn] = nodes
            covered += nodes.map { it.id }
        }
        val rest = tree.filter { it.id !in covered }
        if (!olderHidden) return Groups(byTurn, rest)
        val byId = rest.associateBy { it.id }
        fun rootOf(n: CBoxNode): CBoxNode {
            var cur = n
            val seen = hashSetOf(n.id)
            while (true) {
                val p = cur.parent ?: break
                val up = byId[p] ?: break
                if (!seen.add(p)) break
                cur = up
            }
            return cur
        }
        val liveRoots = rest.filter { it.isRunning || (it.turn == null && it.parent == null) }.map { rootOf(it).id }.toSet()
        return Groups(byTurn, rest.filter { rootOf(it).id in liveRoots })
    }

    private fun withDescendants(nodes: List<CBoxNode>, rootFilter: (CBoxNode) -> Boolean): List<CBoxNode> {
        val ids = nodes.map { it.id }.toSet()
        val keep = nodes.filter { (it.parent == null || it.parent !in ids || it.parent == it.id) && rootFilter(it) }
            .map { it.id }.toMutableSet()
        var grew = true
        while (grew) {
            grew = false
            for (n in nodes) if (n.id !in keep && n.parent != null && n.parent in keep) { keep += n.id; grew = true }
        }
        return nodes.filter { it.id in keep }
    }

    /** Status-line summary of running nodes: "1 agent" / "3 agents", null when none. */
    fun summary(nodes: List<CBoxNode>): String? = summary(running = nodes.count { it.isRunning })

    /** reference app: the session's `agents_running` count until its tree is known ([nodes] null). */
    fun summary(nodes: List<CBoxNode>?, fallbackRunning: Int): String? =
        if (nodes != null) summary(nodes) else summary(running = fallbackRunning)

    /** Agents running in a session: its tree's count once the tree is known ([nodes] non-null), else [fallbackRunning]. */
    fun running(nodes: List<CBoxNode>?, fallbackRunning: Int): Int =
        nodes?.count { it.isRunning } ?: fallbackRunning

    private fun summary(running: Int): String? = when {
        running <= 0 -> null
        running == 1 -> "1 agent"
        else -> "$running agents"
    }
}

/**
 * The bottom strip above the composer (the Claude Code agents band): one compact row per RUNNING sub-agent,
 * `● coder  fix desk scaling · opus/h · 2m14s · 29k/1M`. Finished agents leave at once (no 5 s linger: the tree
 * sheet keeps them as history); nothing running = no strip at all. At most [MAX_ROWS] rows, then "+N more".
 */
internal object CBoxStrip {
    const val MAX_ROWS = 3

    /** [rows]: (indent prefix, node) in tree order; [more]: running agents not shown. Empty rows = strip hidden. */
    data class Strip(val rows: List<Pair<String, CBoxNode>>, val more: Int) {
        val visible get() = rows.isNotEmpty()
    }

    /**
     * Running nodes only. A running child sits under its running parent (`└ `); one whose parent finished becomes a
     * root, so it still shows.
     */
    fun of(nodes: List<CBoxNode>?, max: Int = MAX_ROWS): Strip {
        val running = nodes.orEmpty().filter { it.isRunning }
        if (running.isEmpty()) return Strip(emptyList(), 0)
        val all = CBoxTreeLayout.rows(running, maxChildren = Int.MAX_VALUE).mapNotNull { r -> r.node?.let { r.prefix to it } }
        val shown = all.take(maxOf(1, max))
        return Strip(shown, running.size - shown.size)
    }

    /** Context: "29k/1M" when the window is known, else just "29k"; null without a token count. */
    fun context(tokens: Int?, window: Int?): String? {
        val used = tokens?.takeIf { it > 0 } ?: return null
        val w = window?.takeIf { it > 0 } ?: return CBoxNodeStyle.tokens(used)
        return CBoxNodeStyle.tokens(used) + "/" + windowText(w)
    }

    /** 1_000_000 → "1M", 200_000 → "200k" (a window is a round number: no "1.0M"). */
    fun windowText(n: Int): String = if (n >= 1_000_000 && n % 1_000_000 == 0) "${n / 1_000_000}M" else CBoxNodeStyle.tokens(n)

    /** The right-hand meta: `opus/h · 2m14s · 29k/1M` (empty parts skipped); the clock ticks from `started`. */
    fun meta(node: CBoxNode, now: Double, skew: Double): String = buildList {
        CBoxNodeStyle.modelEffort(node).takeIf(String::isNotEmpty)?.let(::add)
        CBoxNodeStyle.clock(node, now, skew)?.let(::add)
        context(node.tokens, node.contextWindow)?.let(::add)
    }.joinToString(" · ")

    /** The whole row as one line (tests, TalkBack): `coder  fix desk scaling · opus/h · 2m14s · 29k/1M`. */
    fun line(node: CBoxNode, now: Double, skew: Double): String {
        val tail = listOf(node.label, meta(node, now, skew)).filter(String::isNotEmpty).joinToString(" · ")
        return if (tail.isEmpty()) node.type else "${node.type}  $tail"
    }
}

/**
 * The chat's per-turn tree, folded like Claude Code's transcript (`⎿ Done`): running agents stay live; a finished agent
 * whose whole subtree is finished folds to ONE dim line `✓ coder  fix desk scaling · Done · 2m14s · 29k`; when every
 * agent of the turn is finished the whole block folds to `✓ 3 agents done · 4m10s`. A tap unfolds (the tree sheet keeps
 * the full history).
 */
internal object CBoxInline {
    fun finished(n: CBoxNode) =
        n.state == CBoxNode.State.Done || n.state == CBoxNode.State.Failed || n.state == CBoxNode.State.Stopped

    /** The whole block folds: there are agents and every one of them finished. */
    fun blockDone(nodes: List<CBoxNode>) = nodes.isNotEmpty() && nodes.all(::finished)

    /** Ids of finished nodes whose descendants all finished too (cycle-safe): each folds to one line. */
    fun foldable(nodes: List<CBoxNode>): Set<String> {
        val ids = nodes.map { it.id }.toSet()
        val kids = HashMap<String, MutableList<CBoxNode>>()
        for (n in nodes) n.parent?.takeIf { it in ids && it != n.id }?.let { kids.getOrPut(it) { mutableListOf() } += n }
        fun allDone(n: CBoxNode, seen: MutableSet<String>): Boolean =
            finished(n) && kids[n.id].orEmpty().all { !seen.add(it.id) || allDone(it, seen) }
        return nodes.filter { allDone(it, hashSetOf(it.id)) }.map { it.id }.toSet()
    }

    /** ✓ done, ✗ failed, ◼ stopped. */
    fun glyph(n: CBoxNode) = when (n.state) { CBoxNode.State.Failed -> "✗"; CBoxNode.State.Stopped -> "◼"; else -> "✓" }

    fun word(n: CBoxNode) = when (n.state) { CBoxNode.State.Failed -> "Failed"; CBoxNode.State.Stopped -> "Stopped"; else -> "Done" }

    /** `coder  fix desk scaling · Done · 2m14s · 29k` (after the glyph); [hidden] = folded descendants (`· +2`). */
    fun doneLine(n: CBoxNode, now: Double, skew: Double, hidden: Int = 0): String {
        val parts = buildList {
            if (n.label.isNotEmpty()) add(n.label)
            add(word(n))
            n.badge?.takeIf { it.isNotEmpty() && !it.equals(word(n), true) && !it.equals(n.state.wire, true) }?.let(::add)
            CBoxNodeStyle.clock(n, now, skew)?.takeIf { it != "—" }?.let(::add)
            n.tokens?.takeIf { it > 0 }?.let { add(CBoxNodeStyle.tokens(it)) }
            if (hidden > 0) add("+$hidden")
        }
        return "${n.type}  " + parts.joinToString(" · ")
    }

    /** First start to last end of the block, null when no node has both. */
    fun span(nodes: List<CBoxNode>): Double? {
        val start = nodes.map { it.started }.filter { it > 0 }.minOrNull() ?: return null
        val end = nodes.mapNotNull { it.ended }.filter { it > 0 }.maxOrNull() ?: return null
        return maxOf(0.0, end - start)
    }

    /** `✓ 3 agents done · 4m10s`; `✗ 3 agents done · 1 failed · 4m10s` when any failed. */
    fun blockLine(nodes: List<CBoxNode>): String {
        val failed = nodes.count { it.state == CBoxNode.State.Failed }
        val n = nodes.size
        return buildList {
            add((if (failed > 0) "✗ " else "✓ ") + if (n == 1) "1 agent done" else "$n agents done")
            if (failed > 0) add("$failed failed")
            span(nodes)?.let { add(CBoxClock.format(it)) }
        }.joinToString(" · ")
    }
}
