package com.ikohub.claude

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.sp

// ---- New-tab sheet: reference app v0.10.1 CBoxNewSheet (consoles removed as in 0.10.2), in the user's colours and font ----

/**
 * Model segments (wire value → label), reference app order. "" = Default: no `--model` flag, so Claude uses the PC's own
 * settings exactly like a plain `claude` (feedback 2026-11-22); the explicit picks stay available.
 */
internal val NEW_SHEET_MODELS = listOf("" to "Default", "opus" to "Opus", "sonnet" to "Sonnet", "haiku" to "Haiku")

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
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NewSheet(ui: ClaudeBoxUi, onClaude: (String, String, String, String?) -> Unit,
                      onDismissError: () -> Unit, onCancel: (() -> Unit)? = null, machines: CBoxRouter? = null) {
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
    var text by rememberSaveable { mutableStateOf("") }
    val folders = newSheetFolders(machineCwds)
    LaunchedEffect(machineCwds, cwdKey) { fixFolder(cwd, machineCwds)?.let { cwd = it; prefs.put(cwdKey, it) } }
    val opening = "new" in ui.busy
    val canCreate = cboxCanCreateOn(machines, runOn, ui.store)
    val reach = machines?.reach?.collectAsState()?.value
    val fellBackFrom = machines?.fellBackFrom?.collectAsState()?.value
    val machineUp = cboxStartEnabled(machines, runOn, reach)
    val focus = LocalFocusManager.current
    Haptics(opening, ui.error)

    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        SheetHeader("New tab", leading = onCancel?.let { "Cancel" to it })
        ui.error?.let { SheetErrorLine(it, onDismissError) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (machines != null) CBoxRunOnRow(machines)
            Group("Folder") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    folders.forEach { f ->
                        FilterChip(shortCwd(f), f == cwd) { cwd = f; prefs.put(cwdKey, f) }
                    }
                }
            }
            Group("Model") {
                FlatSegments(NEW_SHEET_MODELS, claudeModel) { claudeModel = it; prefs.put("model", it) }
            }
            Group("Effort") {
                FlatSegments(NEW_SHEET_EFFORTS, effort) { effort = it; prefs.put("effort", it) }
            }
            Group("First message (optional)") {
                Box(Modifier.fillMaxWidth().background(TermColors.raisedHigh, RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)) {
                    BasicTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 6,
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
            if (!canCreate) Text(liveLimitNote(cboxLiveLimitOn(machines, runOn, ui.store)), style = Term.small, color = Term.waiting)
            StartButton(opening, enabled = !opening && canCreate && machineUp, dimmed = !canCreate || !machineUp) {
                focus.clearFocus()
                val first = text.trim()
                onClaude(cwd, claudeModel, createEffort(effort), first.ifEmpty { null })
            }
            Text(newSheetFootnote(runOn, fellBackFrom, reach), style = Term.small, color = TermColors.dim)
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

/** A titled group of the form (reference app `group`). */
@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim)
        content()
    }
}

/** The lighter fill of a selected chip / segment (reference app `Theme.card2`): the user sets surfaceVariant above raisedHigh. */
private val selectedFill: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant

/**
 * reference app `FilterChip`: a 30 dp capsule; selected = text colour on the lighter fill with a faint ring, others dim. Laid out
 * 30 dp tall (rows 6 dp apart, as on the reference app); Compose widens the touch target to the 48 dp minimum by itself.
 */
@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    Text(label, style = Term.small.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
        color = if (selected) TermColors.text else TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.height(30.dp).clip(CircleShape)
            .background(if (selected) selectedFill else TermColors.raisedHigh)
            .border(1.dp, if (selected) TermColors.text.copy(alpha = 0.18f) else Color.Transparent, CircleShape)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton) { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp))
}

/** reference app `FlatSegments`: a raised track, the selected item a lighter pill (32 dp tall in a 38 dp track). */
@Composable
private fun FlatSegments(items: List<Pair<String, String>>, selection: String, onSelect: (String) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().height(38.dp).background(TermColors.raisedHigh, RoundedCornerShape(12.dp)).padding(horizontal = 1.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEach { (value, label) ->
            val on = value == selection
            Box(Modifier.weight(1f).fillMaxHeight().semantics { selected = on }
                .clickable(role = Role.Tab) {
                    if (!on) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    onSelect(value)
                }
                .padding(vertical = 3.dp, horizontal = 2.dp)) {
                Box(Modifier.fillMaxWidth().fillMaxHeight().background(if (on) selectedFill else Color.Transparent, RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center) {
                    Text(label, style = Term.body.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                        color = if (on) TermColors.text else TermColors.dim, maxLines = 1)
                }
            }
        }
    }
}

/** reference app `PrimaryButtonStyle` "Start Claude": full width, accent fill; spinner + "Starting Claude…" while busy. */
@Composable
private fun StartButton(busy: Boolean, enabled: Boolean, dimmed: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().alpha(if (dimmed) 0.5f else 1f)
        .background(TermColors.accent, RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.bg, strokeWidth = 1.5.dp)
            Box(Modifier.size(8.dp))
        }
        Text(if (busy) "Starting Claude…" else "Start Claude",
            style = Term.strong.copy(fontSize = 16.sp), color = TermColors.bg)
    }
}
