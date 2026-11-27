package com.ikohub.files

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.ikohub.ui.HubIcon
import com.ikohub.ui.HubIconView
import androidx.compose.ui.unit.dp

internal enum class FilesMode { Send, Receive }

private val OnlineGreen = Color(0xFF7BD88F)

@Composable
private fun StatusDot(state: Reachability, modifier: Modifier = Modifier) {
    val color = when (state) {
        Reachability.Online -> OnlineGreen
        Reachability.Offline -> MaterialTheme.colorScheme.error
        Reachability.Unknown -> MaterialTheme.colorScheme.outline
    }
    Box(modifier.size(9.dp).clip(CircleShape).background(color))
}

internal fun reachabilityLabel(state: Reachability) = when (state) {
    Reachability.Online -> "online"
    Reachability.Offline -> "offline"
    Reachability.Unknown -> "checking…"
}

/** Top card: which machine files are sent to and received from. */
@Composable
internal fun MachinePicker(selected: FileMachine, status: Map<FileMachine, Reachability>, onSelect: (FileMachine) -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Machine", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (machine in FileMachine.entries) {
                    val active = machine == selected
                    val state = status[machine] ?: Reachability.Unknown
                    Surface(
                        onClick = { onSelect(machine) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = if (active) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                    ) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(state)
                                Spacer(Modifier.width(6.dp))
                                Text(machine.label, maxLines = 1, style = MaterialTheme.typography.titleSmall,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                            }
                            Text(reachabilityLabel(state), style = MaterialTheme.typography.labelSmall,
                                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Text(selected.shares, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The two cards under the picker: Send (phone → machine) and Receive (machine → phone). */
@Composable
internal fun ModeCards(mode: FilesMode, machine: FileMachine, onMode: (FilesMode) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ModeCard(Modifier.weight(1f), "Send", "Phone → ${machine.label}", HubIcon.ArrowUp, mode == FilesMode.Send) { onMode(FilesMode.Send) }
        ModeCard(Modifier.weight(1f), "Receive", "${machine.label} → phone", HubIcon.ArrowDown, mode == FilesMode.Receive) { onMode(FilesMode.Receive) }
    }
}

@Composable
private fun ModeCard(modifier: Modifier, title: String, subtitle: String, arrow: HubIcon, active: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        border = if (active) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(CircleShape)
                .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center) {
                HubIconView(arrow, if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    20.dp)
            }
            Column(Modifier.padding(start = 10.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun SendPanel(machine: FileMachine, onPhotos: () -> Unit, onFiles: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Send to ${machine.label}", style = MaterialTheme.typography.titleMedium)
            Text("Files land in ${machine.drop} on ${machine.label}. Nothing there is ever replaced: " +
                "a file with the same name is saved as “name (2)”. Up to 2 GB each.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPhotos) { Text("Photos & videos") }
                OutlinedButton(onClick = onFiles) { Text("Choose files") }
            }
        }
    }
}

/** "Ask Sonnet": describe a file in plain words; Sonnet ranks the machine's shared files. */
@Composable
internal fun FinderPanel(
    machine: FileMachine,
    query: String,
    onQuery: (String) -> Unit,
    finding: Boolean,
    error: String?,
    result: FindResult?,
    onFind: () -> Unit,
    onClear: () -> Unit,
    row: @Composable (FoundFile) -> Unit,
) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ask Sonnet", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (result != null || error != null) TextButton(onClick = onClear) { Text("Clear") }
            }
            Text("Describe the file and Sonnet looks through ${machine.label}’s shared folders.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = query, onValueChange = { if (it.length <= 300) onQuery(it) },
                modifier = Modifier.fillMaxWidth(), enabled = !finding, maxLines = 3,
                placeholder = { Text("e.g. the pdf I downloaded yesterday about taxes") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (query.isNotBlank()) onFind() }),
                shape = RoundedCornerShape(14.dp),
            )
            Button(onClick = onFind, enabled = !finding && query.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text(if (finding) "Sonnet is looking…" else "Find it")
            }
            if (finding) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("This can take up to a minute.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            error?.let { FileError(it) }
            result?.let { found ->
                Text(when {
                    found.files.isEmpty() && found.note != null -> found.note
                    found.files.isEmpty() -> "Sonnet found nothing that matches. Try other words or browse below."
                    found.files.size == 1 -> "Best match — tap to download."
                    else -> "${found.files.size} likely matches, best first — tap one to download."
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (file in found.files) row(file)
            }
        }
    }
}

@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = modifier.padding(top = 4.dp))
}

@Composable
internal fun ClickableNote(text: String, onClick: () -> Unit) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(4.dp))
}
