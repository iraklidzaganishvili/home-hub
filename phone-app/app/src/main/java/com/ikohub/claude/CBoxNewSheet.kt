package com.ikohub.claude

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.semantics.contentDescription
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubButton
import com.ikohub.ui.kit.HubChip
import com.ikohub.ui.kit.HubMotion
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---- New-tab sheet: reference app v0.10.1 CBoxNewSheet (consoles removed as in 0.10.2), in the user's colours and font ----

/**
 * Model segments (wire value → label), reference app order. "" = Default: no `--model` flag, so Claude uses the PC's own
 * settings exactly like a plain `claude` (feedback 2026-11-22); the explicit picks stay available.
 */
internal val NEW_SHEET_MODELS = listOf("" to "Default", "opus" to "Opus", "sonnet" to "Sonnet", "haiku" to "Haiku")

/** The Opus versions known when this was built; newer ones are learned from the chats ([opusVersions]). */
internal val KNOWN_OPUS = listOf("5.6", "5.5")

/** Every Opus version known, newest first: [KNOWN_OPUS], [saved] ones and those the chats' status lines name. */
internal fun opusVersions(saved: String, models: Collection<String?>): List<String> =
    (KNOWN_OPUS + saved.split(',') + models.mapNotNull { m -> m?.let { Regex("""(?i)^opus (\d+\.\d+)""").find(it)?.groupValues?.get(1) } })
        .filter { Regex("""\d+\.\d+""").matches(it) }.distinct()
        .sortedWith(compareByDescending<String> { it.substringBefore('.').toInt() }.thenByDescending { it.substringAfter('.').toInt() })

/**
 * The New chat sheet's models (12-22, the user: pick the Opus version, the newest by default): [NEW_SHEET_MODELS] with the
 * newest version beside "Opus" (the alias always starts the newest), then the two before it by their full name.
 */
internal fun newSheetModels(opus: List<String>): List<Pair<String, String>> = NEW_SHEET_MODELS.flatMap { (value, label) ->
    if (value != "opus") listOf(value to label)
    else listOf("opus" to "Opus ${opus.first()}") + opus.drop(1).take(2).map { "claude-opus-" + it.replace('.', '-') to "Opus $it" }
}

/** A pick the sheet remembers for the next chat: an older version is for one chat only, the next starts on the newest. */
internal fun rememberedModel(model: String): String = if (NEW_SHEET_MODELS.any { it.first == model }) model else NEW_SHEET_DEFAULT_MODEL

/** Effort segments (wire value → label), reference app labels. "" = Default: no `--effort` flag. */
internal val NEW_SHEET_EFFORTS = listOf("" to "Default", "low" to "Low", "medium" to "Med", "high" to "High", "max" to "Max")

/** Efforts the PC accepts (pc-agent `EFFORTS`, reference app `CBoxEffort.accepted`); anything else is sent as "high". */
internal val ACCEPTED_EFFORTS = setOf("low", "medium", "high", "xhigh", "max")

/** Defaults on first use: Default model and effort (blank = no flag; the wire body leaves them out). */
internal const val NEW_SHEET_DEFAULT_CWD = "~"
internal const val NEW_SHEET_DEFAULT_MODEL = ""
internal const val NEW_SHEET_DEFAULT_EFFORT = ""

/** The PC's allowed folders only; before the list arrives, "~" stands in. */
internal fun newSheetFolders(cwds: List<String>): List<String> = cwds.distinct().ifEmpty { listOf(NEW_SHEET_DEFAULT_CWD) }

/**
 * Moves a stored folder onto an allowed one (reference app `fixFolder`): null = keep [stored]. "~" means the home folder the PC
 * lists; a stale choice is not offered (it would just fail with `bad_cwd`); before the list arrives nothing changes.
 */
internal fun fixFolder(stored: String, cwds: List<String>): String? {
    val list = newSheetFolders(cwds)
    if (stored in list) return null
    if (stored == NEW_SHEET_DEFAULT_CWD) list.firstOrNull { shortCwd(it) == "~" }?.let { return it }
    if (cwds.isEmpty()) return null
    return list.first()
}

/** The effort a create sends: the chosen one if the PC accepts it, else Default (blank = no `--effort`). */
internal fun createEffort(effort: String) = if (effort in ACCEPTED_EFFORTS) effort else NEW_SHEET_DEFAULT_EFFORT

/** Shown instead of starting when every live slot is taken. */
internal fun liveLimitNote(limit: Int) = "$limit Claude tabs are already running. Close one first."

internal const val NEW_SHEET_FOOTNOTE = "Runs on the PC in the background. The phone and the PC share one session."

/** Folder, model and effort persist across launches (reference app keys cbox.cwd / cbox.model / cbox.effort). */
private class NewSheetPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cbox_new_sheet", Context.MODE_PRIVATE)
    fun get(key: String, default: String) = prefs.getString(key, null) ?: default
    fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()

    init { migrateNewSheetDefaults({ prefs.getString(it, null) }, ::put) }
}

/**
 * 1.11.0: what the New chat sheet would start with right now (the picked machine's saved folder, moved onto an
 * allowed one; saved model; saved effort as sent), for a chat started without the sheet (a lock-screen press).
 */
internal fun newChatDefaults(context: Context, machines: CBoxRouter?, store: CBoxStore): Triple<String, String, String> {
    val prefs = NewSheetPrefs(context)
    val runOn = machines?.picked?.value ?: CBoxMachine.Pc
    val stored = prefs.get(if (runOn == CBoxMachine.Pc) "cwd" else "cwd.${runOn.id}", NEW_SHEET_DEFAULT_CWD)
    val cwd = fixFolder(stored, cboxSheetCwds(machines, runOn, store)) ?: stored
    return Triple(cwd, prefs.get("model", NEW_SHEET_DEFAULT_MODEL), createEffort(prefs.get("effort", NEW_SHEET_DEFAULT_EFFORT)))
}

/** The one-time migration's flag key in the new-chat sheet's prefs. */
internal const val NEW_SHEET_DEFAULTS_MIGRATED = "defaults_v182"

/**
 * 1.8.2 made "Default" (no --model / --effort) the new-chat default, but a phone that had saved Opus / High kept
 * sending them. Once per install the saved model and effort go back to Default; a pick made after that sticks.
 */
internal fun migrateNewSheetDefaults(get: (String) -> String?, put: (String, String) -> Unit) {
    if (get(NEW_SHEET_DEFAULTS_MIGRATED) != null) return
    if (get("model") != null) put("model", NEW_SHEET_DEFAULT_MODEL)
    if (get("effort") != null) put("effort", NEW_SHEET_DEFAULT_EFFORT)
    put(NEW_SHEET_DEFAULTS_MIGRATED, "1")
}

/**
 * `+`: start a new Claude tab. Folder chips (the PC's allowed folders), Model and Effort segments, an optional first
 * message, the live-limit note, Start Claude, and a footnote. The sheet stays open until the PC accepted, so a failed
 * start keeps the first message (the error shows under the title).
 *
 * No Console entry: consoles live only in Machines → Terminal (reference app 0.10.2).
 * [onCancel] adds the reference app's "Cancel" in the header.
 * [spoken] (1.11.0, side key / "Talk to Claude"): what the user said becomes the first message and the chat starts by itself
 * with the saved folder, model and effort, once the session list is in and Start is enabled; only once per [spoken].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NewSheet(ui: ClaudeBoxUi, onClaude: (String, String, String, String?) -> Unit,
                      onDismissError: () -> Unit, onCancel: (() -> Unit)? = null, machines: CBoxRouter? = null,
                      spoken: String? = null) {
    val context = LocalContext.current
    val prefs = remember(context) { NewSheetPrefs(context) }
    // 1.9.2 "Run on": folders, cap and the saved folder follow the picked machine (the PC's are the old ones).
    val runOn = machines?.picked?.collectAsState()?.value ?: CBoxMachine.Pc
    machines?.laptopList?.collectAsState()
    val cwdKey = if (runOn == CBoxMachine.Pc) "cwd" else "cwd.${runOn.id}"
    val machineCwds = cboxSheetCwds(machines, runOn, ui.store)
    var cwd by remember(cwdKey) { mutableStateOf(prefs.get(cwdKey, NEW_SHEET_DEFAULT_CWD)) }
    var claudeModel by remember { mutableStateOf(prefs.get("model", NEW_SHEET_DEFAULT_MODEL)) }
    var effort by remember { mutableStateOf(prefs.get("effort", NEW_SHEET_DEFAULT_EFFORT)) }
    val opus = remember(ui.usage) { opusVersions(prefs.get("opus_seen", ""), ui.usage?.sessions?.values?.map { it.model }.orEmpty()) }
    LaunchedEffect(opus) { prefs.put("opus_seen", opus.joinToString(",")) }
    var text by rememberSaveable { mutableStateOf(spoken.orEmpty()) }
    val folders = newSheetFolders(machineCwds)
    LaunchedEffect(machineCwds, cwdKey) { fixFolder(cwd, machineCwds)?.let { cwd = it; prefs.put(cwdKey, it) } }
    val opening = "new" in ui.busy
    val canCreate = cboxCanCreateOn(machines, runOn, ui.store)
    val reach = machines?.reach?.collectAsState()?.value
    val fellBackFrom = machines?.fellBackFrom?.collectAsState()?.value
    val machineUp = cboxStartEnabled(machines, runOn, reach)
    val focus = LocalFocusManager.current
    Haptics(opening, ui.error)
    fun start() {
        focus.clearFocus()
        val first = text.trim()
        onClaude(fixFolder(cwd, machineCwds) ?: cwd, claudeModel, createEffort(effort), first.ifEmpty { null })
    }
    // 1.11.0: a spoken chat starts itself once; a failed start stays here with the words, Start to try again.
    var spokenShown by rememberSaveable { mutableStateOf(spoken) }
    var spokenStarted by rememberSaveable { mutableStateOf<String?>(null) }
    val startEnabled = !opening && canCreate && machineUp
    LaunchedEffect(spoken, startEnabled, ui.loaded) {
        if (spoken == null || spokenStarted == spoken) return@LaunchedEffect
        // The sheet was already open (something else typed): the new words replace it, once.
        if (spokenShown != spoken) { text = spoken; spokenShown = spoken }
        if (ui.loaded && startEnabled) { spokenStarted = spoken; start() }
    }

    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        if (onCancel != null) SheetHeader("New chat", leading = "Cancel" to onCancel)
        else Text("New chat", Modifier.padding(horizontal = 20.dp).semantics { heading() }, style = Term.title17, color = TermColors.text)
        ui.error?.let { SheetErrorLine(it, onDismissError) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // What Claude should do comes first; the rest keeps the last choice, so New chat → Start is two taps.
            run {
                Box(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.card)
                    .padding(horizontal = 16.dp, vertical = 14.dp)) {
                    BasicTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 8,
                        textStyle = Term.body.copy(color = TermColors.text), cursorBrush = SolidColor(TermColors.accent),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        decorationBox = { inner ->
                            Box {
                                if (text.isEmpty()) Text("What should Claude do?", style = Term.body, color = TermColors.faint)
                                inner()
                            }
                        })
                }
            }
            if (machines != null) CBoxRunOnRow(machines)
            FolderRow(folders, cwd) { cwd = it; prefs.put(cwdKey, it) }
            Choice("Model") { ModelChips(newSheetModels(opus), claudeModel) { claudeModel = it; prefs.put("model", rememberedModel(it)) } }
            Choice("Effort") { FlatSegments(NEW_SHEET_EFFORTS, effort) { effort = it; prefs.put("effort", it) } }
            if (!canCreate) Text(liveLimitNote(cboxLiveLimitOn(machines, runOn, ui.store)), style = Term.small, color = Term.waiting)
            HubButton(if (opening) "Starting Claude…" else "Start Claude", Modifier.fillMaxWidth().padding(top = 4.dp), enabled = startEnabled || opening,
                busy = opening) { start() }
            Text(newSheetFootnote(runOn, fellBackFrom, reach), style = Term.small, color = TermColors.dim, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Error haptic for a start (reference app `resultHaptic`) when it ends with an error. The success haptic is the call site's:
 * it fires when the PC accepted with the sheet still open, so a Cancel / swipe-down while starting stays silent. */
@Composable
private fun Haptics(opening: Boolean, error: String?) {
    val haptic = LocalHapticFeedback.current
    var was by remember { mutableStateOf(false) }
    LaunchedEffect(opening) {
        if (was && !opening && error != null) haptic.performHapticFeedback(HapticFeedbackType.Reject)
        was = opening
    }
}

/** A sheet's title bar (reference app inline navigation title): optional leading / trailing text keys, title centred. */
@Composable
internal fun SheetHeader(title: String, leading: Pair<String, () -> Unit>? = null, trailing: Pair<String, () -> Unit>? = null) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp)) {
        leading?.let { (label, onClick) ->
            Box(Modifier.align(Alignment.CenterStart)) { TextKey(label, color = TermColors.text, onClick = onClick) }
        }
        Text(title, style = Term.strong, color = TermColors.text, textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center).semantics { heading() })
        trailing?.let { (label, onClick) ->
            Box(Modifier.align(Alignment.CenterEnd)) { TextKey(label, color = TermColors.accent, onClick = onClick) }
        }
    }
}

@Composable
private fun SheetErrorLine(text: String, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onDismiss).padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text("× ", style = Term.small, color = Term.failed)
        Text(text, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
        Text("dismiss", style = Term.tiny, color = TermColors.faint)
    }
}

/** A choice's name and its options on one line. */
@Composable
private fun Choice(title: String, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.padding(start = 4.dp).width(52.dp), style = Term.label, color = TermColors.dim)
        Box(Modifier.weight(1f)) { content() }
    }
}

/** A chip's name for a folder: its last part; the whole short path when two folders end the same. */
internal fun folderChip(cwd: String, all: List<String>): String {
    fun last(p: String) = p.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { shortCwd(p) }
    return if (all.count { last(it) == last(cwd) } > 1) shortCwd(cwd) else last(cwd)
}

/** The folders in one sideways row by name, opened at the picked one, whose whole path stands under them. */
@Composable
private fun FolderRow(folders: List<String>, cwd: String, onPick: (String) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val picked = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) { picked.bringIntoView() }
    Column {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            folders.forEach { f ->
                HubChip(folderChip(f, folders), f == cwd, (if (f == cwd) Modifier.bringIntoViewRequester(picked) else Modifier)
                    .semantics { contentDescription = shortCwd(f) }, icon = Glyphs.Folder) {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onPick(f)
                }
            }
        }
        Text("Runs in " + shortCwd(cwd), Modifier.padding(start = 4.dp, top = 6.dp), style = Term.label, color = TermColors.dim, maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis)
    }
}

/** The models as chips on as many lines as they need: with the Opus versions they are too many for one pill. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelChips(items: List<Pair<String, String>>, selection: String, onSelect: (String) -> Unit) {
    val haptic = LocalHapticFeedback.current
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { (value, label) ->
            HubChip(label, value == selection) {
                if (value != selection) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onSelect(value)
            }
        }
    }
}

/** The options as one pill; the picked one is filled. 44 dp tall, so every option is a full touch target. */
@Composable
private fun FlatSegments(items: List<Pair<String, String>>, selection: String, onSelect: (String) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(44.dp).clip(CBoxShape.pill).background(TermColors.raisedHigh).padding(4.dp)) {
        items.forEach { (value, label) ->
            val on = value == selection
            val fill by animateColorAsState(if (on) c.primaryContainer else c.primaryContainer.copy(alpha = 0f), HubMotion.fade(), label = "option")
            Box(Modifier.weight(1f).fillMaxHeight().clip(CBoxShape.pill).background(fill).semantics { selected = on }
                .clickable(role = Role.Tab) {
                    if (!on) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    onSelect(value)
                }, contentAlignment = Alignment.Center) {
                Text(label, style = Term.label.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                    color = if (on) c.onPrimaryContainer else TermColors.dim, maxLines = 1)
            }
        }
    }
}
