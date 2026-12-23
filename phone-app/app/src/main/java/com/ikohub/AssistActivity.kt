package com.ikohub

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import com.ikohub.claude.ClaudeVoice

/**
 * 1.11.0: the assistant entry (ACTION_ASSIST: the side key's long-press once home hub is the phone's digital assistant
 * app) and the icon's "Talk to Claude" shortcut. No UI of its own: on a locked phone Android asks to unlock first,
 * then the Claude tab opens listening ([ClaudeVoice]). Nothing is ever sent from the lock screen; unlock cancelled =
 * nothing happens.
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            // Shown over the lock screen only to ask for the unlock (requestDismissKeyguard needs a visible activity).
            setShowWhenLocked(true)
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = open(fromLock = true)
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
        } else {
            open(fromLock = false)
        }
    }

    private fun open(fromLock: Boolean) {
        startActivity(Intent(this, MainActivity::class.java).setAction(ClaudeVoice.START)
            .putExtra(ClaudeVoice.FROM_LOCK, fromLock)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
