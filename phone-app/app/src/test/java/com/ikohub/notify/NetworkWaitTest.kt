package com.ikohub

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import com.ikohub.notify.PhoneWake
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/** Every background sync goes through this wait: it must end, and leave nothing behind. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkWaitTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val callbacks get() = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks
    private fun tell(blocked: Boolean) = callbacks.toList().forEach { it.onBlockedStatusChanged(ShadowNetwork.newInstance(1), blocked) }

    @Test fun goesOnAsSoonAsTheAppMayUseTheNetwork() = runTest {
        val run = launch { PhoneWake.awaitNetwork(context) }
        runCurrent()
        tell(blocked = true)
        advanceTimeBy(20_000)
        assertTrue(run.isActive)
        tell(blocked = false)
        runCurrent()
        assertTrue(run.isCompleted)
        assertEquals(20_000L, currentTime)
        assertTrue(callbacks.isEmpty())
    }

    @Test fun goesOnAfterTheLimitAndLetsAStoppedRunGo() = runTest {
        PhoneWake.awaitNetwork(context)
        assertEquals(PhoneWake.NETWORK_WAIT_MS, currentTime)
        assertTrue(callbacks.isEmpty())
        val stopped = launch { PhoneWake.awaitNetwork(context); fail("went on after it was stopped") }
        runCurrent()
        stopped.cancelAndJoin()
        assertTrue(callbacks.isEmpty())
    }
}
