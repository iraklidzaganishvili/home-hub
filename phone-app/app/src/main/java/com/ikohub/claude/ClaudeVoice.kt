package com.ikohub.claude

import android.speech.RecognizerIntent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 1.11.0: a spoken new chat from outside the app. Holding the side key (home hub set as the phone's digital assistant
 * app) or the launcher icon's "Talk to Claude" shortcut goes through [com.ikohub.AssistActivity] (unlocks first when
 * the phone is locked) to MainActivity with [START]; the Claude tab opens, the speech recognizer comes up, and what
 * the user said starts a normal phone chat through the New chat sheet (a failed start leaves his words in the sheet).
 */
internal object ClaudeVoice {
    const val START = "com.ikohub.claude.VOICE"
    /** Extra on [START]: the press came from the lock screen (AssistActivity had to unlock first). */
    const val FROM_LOCK = "fromLock"

    /**
     * A press. [fromLock] (the user 12-01): a new chat starts at once, so he never lands on the last one, and the words go
     * into it; from an unlocked phone the words go through the New chat sheet as before.
     */
    data class Request(val id: Long, val fromLock: Boolean)

    /** Set (fresh per press) when a spoken chat was asked for; the Claude tab listens and clears it. */
    val request = MutableStateFlow<Request?>(null)

    /** The recognizer intent: the composer mic's, with a prompt saying where the words go. */
    fun intent(): android.content.Intent = CBoxDictation.intent().putExtra(RecognizerIntent.EXTRA_PROMPT, "Talk to Claude")
}

/** Wait after the unlock before the recognizer comes up (the lock screen's exit animation). Milliseconds. */
internal const val LOCK_SETTLE_MS = 400L

/** A lock-screen press's new chat: to start, starting, started (its id kept), or the start failed. */
internal enum class LockStep { None, Create, Creating, Created, Failed }
