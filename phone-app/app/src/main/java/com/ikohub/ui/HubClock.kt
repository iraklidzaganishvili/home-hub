package com.ikohub.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import java.time.Instant

/** The one clock of a screen: rows read it through [live], so a tick redraws only what changed. */
internal class HubClock(at: Instant = Instant.now()) {
    var now: Instant by mutableStateOf(at)
}

/** [make]'s value at the clock's now; whoever reads it is redrawn only when that value changes. */
@Composable
internal fun <T> HubClock.live(vararg keys: Any?, make: (Instant) -> T): State<T> =
    remember(this, *keys) { derivedStateOf(structuralEqualityPolicy()) { make(now) } }
