package com.ikohub.claude.viz

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** Counting cap for live inline WebViews; snapshot state so waiting cards recompose when a slot frees. Main thread. */
internal class VizSlotCounter(val max: Int) {
    var live by mutableIntStateOf(0)
        private set

    fun tryAcquire(): Boolean {
        if (live >= max) return false
        live += 1
        return true
    }

    fun release() {
        if (live > 0) live -= 1
    }
}
