package com.ikohub.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.ikohub.ui.pressShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The new-chat sheet's footnote for a chat on [machine] (the PC's is the old text). */
/** The footnote when the saved pick [fellBackFrom] is down and the chat runs on [machine] instead: says why. */
internal fun newSheetFootnote(machine: CBoxMachine, fellBackFrom: CBoxMachine?, reach: Map<CBoxMachine, CBoxReach>?): String {
    if (fellBackFrom == null || fellBackFrom == machine) return newSheetFootnote(machine)
    val why = runOnReason(reach?.get(fellBackFrom)) ?: "offline"
    return "${fellBackFrom.label} is $why, so this chat runs on ${machine.label}. " + newSheetFootnote(machine)
}

internal fun newSheetFootnote(machine: CBoxMachine) =
    if (machine == CBoxMachine.Pc) NEW_SHEET_FOOTNOTE else "Runs on ${machine.label} in the background. The phone follows it live."

/** The disabled chip's short reason, null while the machine can be picked. */
internal fun runOnReason(reach: CBoxReach?): String? = (reach as? CBoxReach.Down)?.reason

/**
 * "Run on" (1.9.2): one chip per machine (the user's PC · laptop), the same capsule as the sheet's folder chips, 48 dp
 * touch height. The pick persists ([CBoxRouter.pick]); a machine the last health check couldn't reach is dimmed and
 * not tappable, with its reason under the row. Reachability is checked each time the sheet opens.
 */
@Composable
internal fun CBoxRunOnRow(router: CBoxRouter) {
    val picked by router.picked.collectAsState()
    val reach by router.reach.collectAsState()
    LaunchedEffect(router) { router.checkReach() }
    val haptic = LocalHapticFeedback.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Run on", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            router.machines.forEach { m ->
                val selected = m == picked
                val reason = runOnReason(reach[m])
                val enabled = reason == null
                // 12-03: the press shows on the chip, not on the 48 dp touch box around it.
                val press = com.ikohub.ui.rememberPress()
                Text(m.label, style = Term.small.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                    color = when {
                        !enabled -> TermColors.faint
                        selected -> TermColors.text
                        else -> TermColors.dim
                    }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.heightIn(min = 48.dp)
                        .semantics {
                            this.selected = selected
                            if (!enabled) { disabled(); stateDescription = reason ?: "" }
                        }
                        .clickable(interactionSource = press, indication = null, enabled = enabled, role = Role.RadioButton) {
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); router.pick(m)
                        }
                        .padding(vertical = 9.dp)
                        .pressShape(press, CircleShape)
                        .background(if (selected) MaterialTheme.colorScheme.surfaceVariant else TermColors.raisedHigh)
                        .border(1.dp, if (selected) TermColors.text.copy(alpha = 0.18f) else Color.Transparent, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp))
            }
        }
        val notes = router.machines.mapNotNull { m -> runOnReason(reach[m])?.let { "${m.label}: $it" } }
        if (notes.isNotEmpty()) Text(notes.joinToString(" · "), style = Term.tiny, color = TermColors.faint)
    }
}

/** A sessions row's second line with the machine tag in front of the folder: `laptop · ~/hub-sessions`. */
@Composable
internal fun CBoxMachineTagLine(machine: String, cwd: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(machine, style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = TermColors.accent, maxLines = 1,
            modifier = Modifier.background(TermColors.accent.copy(alpha = 0.12f), CircleShape).padding(horizontal = 6.dp, vertical = 1.dp))
        if (cwd.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(cwd, style = Term.small, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
