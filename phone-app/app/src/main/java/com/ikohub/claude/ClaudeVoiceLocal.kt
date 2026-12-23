package com.ikohub.claude

import android.content.Context
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ikohub.voice.Endpointer
import com.ikohub.voice.LocalWhisper
import com.ikohub.voice.MicRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class VoicePhase { Idle, Listening, Transcribing }

/**
 * 12-07: the side key's listen on the phone's own whisper (Snapdragon NPU, as the composer mic) instead of Google's
 * recognizer, which stays the fallback. Records until the user stops talking ([Endpointer]), his Stop, or a second press;
 * the model loads while he talks. Lives as long as the Claude tab: the tab cancels it when it goes.
 */
@Stable
internal class ClaudeLocalVoice(private val context: Context, private val scope: CoroutineScope) {
    private val recorder = MicRecorder()
    private var job: Job? = null
    var phase by mutableStateOf(VoicePhase.Idle); private set
    val level: StateFlow<Float> get() = recorder.level

    /**
     * Starts listening; false when the mic couldn't be opened. [onDone] gets the words, "" when nothing was said, null
     * when whisper failed; never after [cancel].
     */
    fun start(onDone: (String?) -> Unit): Boolean {
        if (phase != VoicePhase.Idle) return true
        if (!recorder.start(Endpointer())) return false
        phase = VoicePhase.Listening
        job = scope.launch {
            launch { runCatching { LocalWhisper.preload(context) } }
            recorder.ended.first { it != null }
            val pcm = recorder.stop()
            phase = VoicePhase.Transcribing
            val text = try { LocalWhisper.transcribe(context, pcm) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            phase = VoicePhase.Idle
            job = null
            onDone(text)
        }
        return true
    }

    /** Stop: ends the recording now and transcribes what was said. */
    fun stop() = recorder.end()

    /** Drops the recording (or the transcription under way); [start]'s callback is not called. */
    fun cancel() {
        job?.cancel()
        job = null
        recorder.cancel()
        phase = VoicePhase.Idle
    }
}

/** "Listening…" (a dot that follows his voice, Stop, Cancel), then "Transcribing…" (Cancel), over the tab's bottom. */
@Composable
internal fun VoiceListeningCard(voice: ClaudeLocalVoice, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val phase = voice.phase
    if (phase == VoicePhase.Idle) return
    val listening = phase == VoicePhase.Listening
    Row(modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(TermColors.raisedHigh)
        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (listening) {
                val level by voice.level.collectAsState()
                val dot by animateDpAsState(8.dp + 16.dp * level, label = "level")
                Box(Modifier.size(dot).background(TermColors.accent, CircleShape))
            } else CircularProgressIndicator(Modifier.size(18.dp), color = TermColors.dim, strokeWidth = 2.dp)
        }
        Spacer(Modifier.width(12.dp))
        Text(if (listening) "Listening…" else "Transcribing…", style = Term.strong, color = TermColors.text,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        if (listening) CardKey("Stop", TermColors.accent) { voice.stop() }
        CardKey("Cancel", TermColors.dim, onCancel)
    }
}

@Composable
private fun CardKey(label: String, color: Color, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(label, style = Term.strong, color = color)
    }
}
