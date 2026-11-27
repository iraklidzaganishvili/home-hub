package com.ikohub.control

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.attempt
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

private enum class PowerAction(val command: String, val label: String) {
    Wake("wake", "Turn on"),
    Shutdown("shutdown", "Turn off"),
    Restart("restart", "Restart"),
    Sleep("sleep", "Sleep"),
    Lock("lock", "Lock"),
    ScreenOff("screen_off", "Screen off"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PcPower(config: HubConfig, api: HubApi, online: Boolean, dismiss: () -> Unit) {
    var action by remember { mutableStateOf<PowerAction?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (online) "PC online" else "PC offline", style = MaterialTheme.typography.titleLarge)
            PowerAction.entries.forEach { item ->
                TextButton(onClick = { action = item }, enabled = !busy && (item == PowerAction.Wake || online)) {
                    Text(item.label)
                }
            }
            status?.let { Text(it) }
        }
    }
    action?.let { pending ->
        AlertDialog(
            onDismissRequest = { action = null },
            title = { Text("${pending.label} this PC?") },
            confirmButton = {
                Button(onClick = {
                    action = null
                    busy = true
                    status = null
                    scope.launch {
                        val outcome = attempt {
                            val request = if (pending == PowerAction.Wake) {
                                api.request(config.hub, "api", "pc", "wake").post("".toRequestBody())
                            } else {
                                val body = """{"action":"${pending.command}"}""".toRequestBody("application/json".toMediaType())
                                api.pc("control", "power").post(body)
                            }
                            api.execute(request.build()) { }
                        }
                        status = outcome.exceptionOrNull()?.message
                            ?: if (pending == PowerAction.Wake) "Wake packet sent." else "Power command sent."
                        busy = false
                    }
                }) { Text(pending.label) }
            },
            dismissButton = { TextButton(onClick = { action = null }) { Text("Cancel") } },
        )
    }
}
