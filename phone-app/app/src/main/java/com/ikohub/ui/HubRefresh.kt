package com.ikohub.ui

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one reload of a screen, shared by its auto-refresh loop and pull-to-refresh.
 * - [reload] runs [action] under a lock; a call that arrives while one is running waits for that
 *   one instead of fetching again (no overlapping or doubled fetches).
 * - [pull] is the user's pull: only it turns the spinner on, for at least [MIN_VISIBLE_MS] so it
 *   never flashes, and it is ignored while the spinner is already on or the gate is disabled.
 * - [enabled] = false (screen left the foreground or the list left composition) cancels a pull
 *   and clears the spinner at once.
 */
class HubRefreshGate(action: suspend () -> Unit) {
    /** The screen's reload; screens may swap it for one that sees their latest state. */
    var action: suspend () -> Unit = action
    private val lock = Mutex()
    private var pullJob: Job? = null

    var refreshing by mutableStateOf(false)
        private set

    var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) {
                pullJob?.cancel()
                pullJob = null
                refreshing = false
            }
        }

    suspend fun reload() {
        if (lock.isLocked) {
            lock.withLock { }
            return
        }
        lock.withLock { action() }
    }

    /**
     * A fetch that starts after this call (after an edit): never joins a reload already running, which may have read
     * the data before the edit; it waits for that one, then fetches again.
     */
    suspend fun reloadFresh() {
        lock.withLock { action() }
    }

    /** Starts a user pull in [scope]; false when it was ignored. */
    fun pull(scope: CoroutineScope): Boolean {
        if (!enabled || refreshing) return false
        refreshing = true
        var self: Job? = null
        self = scope.launch {
            try {
                coroutineScope {
                    launch { delay(MIN_VISIBLE_MS) }
                    try {
                        reload()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The screen shows its own errors; a failed pull just ends.
                    }
                }
            } finally {
                // A newer pull may already own the spinner after a cancel + re-pull.
                if (pullJob === self || pullJob == null) {
                    refreshing = false
                    pullJob = null
                }
            }
        }
        if (self.isActive) pullJob = self
        return true
    }

    companion object {
        const val MIN_VISIBLE_MS = 400L
    }
}

/**
 * Material3 pull-to-refresh in the user's colours with one haptic tick when a pull triggers.
 * The spinner follows [gate] only, so folder loads and auto refreshes never show it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HubRefresh(
    gate: HubRefreshGate,
    modifier: Modifier = Modifier.fillMaxSize(),
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val state = rememberPullToRefreshState()
    SideEffect { if (gate.enabled != enabled) gate.enabled = enabled }
    DisposableEffect(gate) { onDispose { gate.enabled = false } }
    val colors = MaterialTheme.colorScheme
    PullToRefreshBox(
        isRefreshing = gate.refreshing,
        onRefresh = { if (gate.pull(scope)) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) },
        modifier = modifier,
        state = state,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = state,
                isRefreshing = gate.refreshing,
                modifier = Modifier.align(Alignment.TopCenter),
                containerColor = colors.surfaceContainerHigh,
                color = colors.primary,
            )
        },
        content = content,
    )
}
