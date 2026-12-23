package com.ikohub.machines

import com.ikohub.HttpStatusException
import com.ikohub.HubConfig
import com.ikohub.PcSide
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ARCH = "http://100.80.0.1:8791"
private const val WIN = "http://100.98.0.1:8791"
private const val LAPTOP = "http://100.69.0.1:8791"

internal const val FullStatus = """{"v":1,"machine":"pc-arch","checked_at":1797890000,"check_error":null,"last_upgrade_at":1796950000,
 "count":3,"packages":[{"name":"linux-lts","old":"6.18.60-1","new":"6.18.67-1"},{"name":"systemd","old":"259-1","new":"259.1-1"},
 {"name":"systemd","old":"259-1","new":"259.1-1"},{"name":"openssl","old":"3.6.0-1","new":"3.6.1-1"}],
 "aur":[{"name":"yay","old":"12.5","new":"12.6"}],"held":[{"name":"hyprland","old":"0.52","new":"0.53"}],
 "restart_needed":true,"restart_for":["linux-lts","systemd"],"restart_pending":false,"downloaded":true,"due":true,"due_at":1799503200,
 "security":[{"name":"openssl","severity":"High"}],"news":[{"title":"Steps first","url":"https://archlinux.org/news/x/","at":1797800000},
 {"title":"No link","url":"javascript:alert(1)","at":1}],
 "notice":{"id":"ready-1799503200","kind":"ready","title":"3 updates are ready","body":"With a restart."},
 "run":{"state":"failed","phase":"installing","restart":true,"started_at":1797000000,"ended_at":1797000100,"count":3,"error":"No space left."},
 "working":[{"title":"Fix the app","where":"phone"},{"title":"Homework","where":"pc"}]}"""

class UpdatesTest {
    private val config = HubConfig("http://100.64.0.10:8790", ARCH, "tok", ARCH, WIN, laptop = LAPTOP)
    private var now = 1_797_900_000L
    private val store = UpdatesStore { now }
    private val idle = parseUpdates("""{"count":3,"restart_needed":true}""")
    private fun run(state: RunState, restart: Boolean = true, at: Long = now) = UpdateRun(state, "installing", restart, at, 3, null)
    private fun answer(s: UpdateStatus) = store.land(PcId, Result.success(s))
    private fun silence() = store.land(PcId, Result.failure(IOException("timeout")))
    private fun view(id: String = PcId) = updatesView(id, store.snapshot.of(id), store.snapshot.now)

    @Test fun aFullStatusIsRead() {
        val s = parseUpdates(FullStatus)
        assertEquals(3, s.count)
        // A name twice would be the same list key twice.
        assertEquals(listOf("linux-lts", "systemd", "openssl"), s.packages.map(Pack::name))
        assertEquals(Pack("linux-lts", "6.18.60-1", "6.18.67-1"), s.packages[0])
        assertEquals(listOf("linux-lts", "systemd"), s.restartFor)
        assertEquals(listOf("https://archlinux.org/news/x/", null), s.news.map(ArchNews::url))
        assertEquals("ready-1799503200", s.notice?.id)
        assertEquals(UpdateRun(RunState.Failed, "installing", true, 1_797_000_000, 3, "No space left."), s.run)
        assertEquals(listOf(WorkingChat("Fix the app", true), WorkingChat("Homework", false)), s.working)
        assertNull(s.checkError)
    }

    @Test fun aSparseStatusHasNothingAndPressesNothing() {
        val s = parseUpdates("""{"count":0,"checked_at":0,"last_upgrade_at":0,"notice":null,"run":null}""")
        assertEquals(listOf(null, null, null, null), listOf(s.checkedAt, s.lastUpgradeAt, s.notice, s.run))
        answer(s)
        assertNull(view().step)
        // An answer that says nothing of updates must not read as "Up to date".
        assertThrows(IllegalArgumentException::class.java) { parseUpdates("""{"ok":true}""") }
    }

    @Test fun onlyAnArchAgentThatListsUpdatesHasThem() {
        fun pc(side: PcSide?) = updatesBase(PcId, config, side)
        assertEquals(ARCH, pc(PcSide(ARCH, "pc-arch", listOf("cbox", "updates"))))
        assertNull(pc(PcSide(ARCH, "pc-arch", null)))
        assertNull(pc(PcSide(ARCH, "pc-arch", listOf("cbox"))))
        assertNull(pc(null))
        // Windows never, whatever it lists; nor a side that is not the base in use.
        assertNull(updatesBase(PcId, config.copy(pc = WIN), PcSide(WIN, "pc", listOf("updates"))))
        assertNull(updatesBase(PcId, config.copy(pc = WIN), PcSide(ARCH, "pc-arch", listOf("updates"))))
        assertEquals(mapOf(LaptopId to LAPTOP), updatesBases(config, null))
        assertEquals(emptyMap<String, String>(), updatesBases(config.copy(laptop = ""), null))
    }

    @Test fun theInstallRequestCarriesTheChoiceMade() = runBlocking {
        val api = UpdatesApi(config)
        for (restart in listOf(true, false)) {
            val sent = mutableListOf<okhttp3.Request>()
            val each = UpdatesStore { now }.apply { land(PcId, Result.success(idle)) }
            each.install(PcId, restart) { sent += api.installRequest(ARCH, it) }
            // Pressed twice, sent once.
            each.install(PcId, !restart) { sent += api.installRequest(ARCH, it) }
            val request = sent.single()
            assertEquals("POST $ARCH/api/updates/install", "${request.method} ${request.url}")
            assertEquals("""{"restart":$restart}""", Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals("Bearer tok", request.header("Authorization"))
        }
    }

    @Test fun aRestartIsNoTroubleUntilTenMinutesPassed() {
        answer(idle.copy(run = run(RunState.Restarting)))
        now += 30; silence(); now += 60; silence()
        assertTrue(view().restarting); assertNull(view().step)
        now += 600; silence()
        assertFalse(view().restarting); assertEquals(true, view().run?.stuck)
        // On the laptop that is just a closed laptop.
        store.land(LaptopId, Result.success(idle.copy(run = run(RunState.Restarting))))
        now += 700; store.land(LaptopId, Result.failure(IOException("timeout")))
        assertNull(view(LaptopId).run)
        answer(idle.copy(count = 0, run = run(RunState.Ok)))
        assertNull(view().run); assertTrue(view().live)
    }

    @Test fun anInstallWithoutRestartThatGoesSilentIsNotCalledARestart() {
        answer(idle.copy(run = run(RunState.Running, restart = false)))
        silence(); now += 60; silence()
        assertFalse(view().restarting); assertNull(view().step)
        assertEquals(Going.Running, store.snapshot.of(PcId).going(now))
    }

    @Test fun aRefusedInstallSaysWhyAndCanBePressedAgain() = runBlocking {
        answer(idle)
        store.install(PcId, true) { throw HttpStatusException(409, "An update is already running.") }
        assertEquals("An update is already running.", view().message)
        assertEquals(UpdateStep.UpdateAndRestart, view().step)
    }

    @Test fun anInstallNobodyAnsweredIsNeitherARestartNorPressableUntilTheMachineSpeaks() = runBlocking {
        answer(idle)
        store.install(PcId, true) { throw IOException("timeout") }
        assertNull(view().step)
        silence(); now += 30; silence()
        assertFalse(view().restarting); assertNull(view().step)
        now += 60; answer(idle)
        assertEquals(UpdateStep.UpdateAndRestart, view().step)
        // The other way round: it had started.
        store.install(PcId, true) { throw IOException("timeout") }
        answer(idle.copy(run = run(RunState.Running)))
        assertEquals(Going.Running, store.snapshot.of(PcId).going(now)); assertNull(view().message)
    }

    @Test fun theOldRunIsNotTakenForTheNewOne() = runBlocking {
        val failed = idle.copy(run = run(RunState.Failed, at = now - 500))
        answer(failed)
        store.install(PcId, true) {}
        answer(failed)
        assertEquals(Going.Starting, store.snapshot.of(PcId).going(now)); assertNull(view().failed)
    }

    @Test fun aLateAnswerDoesNotReplaceANewerOne() = runBlocking {
        store.refresh(PcId) { store.refresh(PcId) { idle.copy(count = 0) }; idle }
        assertEquals(0, store.snapshot.of(PcId).status?.count)
    }
}
