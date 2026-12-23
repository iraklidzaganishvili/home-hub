package com.ikohub.machines

import com.ikohub.HttpStatusException
import com.ikohub.PcSide
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the tab claims about the machines after good, missed and failed polls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MachinesStoreTest {
    private var now = 1_797_900_000L
    private val store = MachinesStore { now }
    private val arch = PcSide("http://arch", "pc-arch", listOf("cbox"))

    private fun row(id: String, cpu: Int = 10, extra: String = "") = """{"id":"$id","name":"$id","online":true,"stats":{"cpuPct":$cpu,
        "memory":{"total":100,"used":40}}$extra}"""
    private fun servers(vararg rows: String) = Result.success(parseMachines("""{"machines":[${rows.joinToString(",")}]}"""))
    private val pc = Machine("pc", "pc", "", online = true, stats = parseMachine(JSONObject(row("pc")))!!.stats)
    private fun ui(side: PcSide? = arch) = machinesUi(store.snapshot, side)

    private fun fine() { store.onServers(servers(row("laptop"), row("pi"))); store.onPc(pc, "http://arch") }

    @Test fun theServersOwnPcRowIsNotASecondPc() {
        store.onServers(servers(row("laptop"), row("pi"), row("pc", extra = ""","os":"Arch","features":["cbox"],"limited":true""")))
        store.onPc(pc, "http://arch")
        assertEquals(listOf("laptop", "pi"), ui().servers!!.map { it.id })
        assertEquals("All fine", ui().headline)
        // Nor does it reappear from what was remembered when the next poll fails.
        now += 60
        store.onServers(Result.failure(IOException("x")))
        assertEquals(listOf("laptop", "pi"), ui().servers!!.map { it.id })
    }

    @Test fun oneMissedPollChangesNothingALongerSilenceKeepsTheNumbers() {
        fine()
        now += 10
        store.onServers(Result.failure(IOException("timeout")))
        assertTrue(ui().servers!!.all { it.online })
        now += 20
        store.onServers(Result.failure(IOException("timeout")))
        store.onPc(pc, "http://arch")
        assertTrue(ui().servers!!.none { it.online })
        assertEquals(10, ui().servers!![0].meters.first().value)
        // One line for the machine that carries both, not a second one that claims pi is down.
        assertEquals(listOf("laptop"), ui().problems.map { it.machine })
    }

    @Test fun aSleepingPcIsNotAProblemAndNoNetworkIsNotASleepingPc() {
        fine()
        now += 60
        store.onServers(servers(row("laptop"), row("pi")))
        store.onPc(offline("pc"), "http://arch")
        assertEquals(PcMode.Off, ui().pc.mode)
        assertTrue(ui().problems.isEmpty())
        now += 60
        store.onServers(Result.failure(IOException("timeout")))
        assertTrue(ui().offline)
        assertEquals(PcMode.Unknown, ui().pc.mode)
    }

    @Test fun switchingOsDropsTheOtherOnesNumbers() {
        fine()
        store.onPc(pcWithoutStats, "http://windows")
        assertNull(store.snapshot.pc!!.stats)
        assertFalse("pc" in store.snapshot.history)
    }

    @Test fun aRefusedTokenIsNotCalledSilence() {
        store.onServers(Result.failure(HttpStatusException(401, "x")))
        store.onPc(offline("pc", Trouble.Refused), "http://arch")
        assertFalse(ui().offline)
        assertTrue(ui().problems.any { it.machine == "laptop" && "token" in it.text })
        assertEquals(PcMode.Unknown, ui().pc.mode)
    }

    private fun machine(id: String, services: List<Service> = emptyList(), containers: List<Container> = emptyList(), stats: Stats? = pc.stats) =
        Machine(id, id, "", online = true, stats = stats, services = services, containers = containers)
    private fun svc(name: String, state: String, sub: String = "") = Service(name, name, "", state == "active", state, sub, now - 240)

    @Test fun stoppedServicesCountOnTheServersOnlyFailedOnesOnThePc() {
        val services = listOf(svc("up", "active", "running"), svc("off", "inactive"), svc("bad", "failed"), svc("loop", "activating", "auto-restart"), svc("starting", "activating", "start"))
        assertEquals(setOf("s/off", "s/bad", "s/loop"), problemsOf(machine("pi", services), emptyMap(), now).map { it.key.substringAfter('/') }.toSet())
        assertEquals(setOf("s/bad", "s/loop"), problemsOf(machine("pc", services), emptyMap(), now).map { it.key.substringAfter('/') }.toSet())
    }

    @Test fun aContainerThatEndedMonthsAgoIsNotNews() {
        val containers = listOf(Container("old", "exited", "Exited (255) 2 months ago"), Container("new", "exited", "Exited (137) 20 minutes ago"),
            Container("sick", "running", "Up 2 hours (unhealthy)"), Container("fine", "running", "Up 2 weeks (healthy)"))
        assertEquals(setOf("new", "sick"), problemsOf(machine("pi", containers = containers), emptyMap(), now).map { it.key.substringAfterLast('/') }.toSet())
    }

    @Test fun aHeatSpikeOfOneSampleIsNotAProblem() {
        val hot = machine("pi", stats = pc.stats!!.copy(temps = listOf(Temp("CPU", 91.0))))
        fun temps(vararg v: Float) = mapOf("temp" to v.mapIndexed { i, x -> Sample(now + i, x) })
        assertTrue(problemsOf(hot, temps(0.6f, 0.6f, 0.91f), now).isEmpty())
        assertEquals(1, problemsOf(hot, temps(0.6f, 0.9f, 0.9f, 0.91f), now).size)
    }

    @Test fun noTerminalWhileThePcThatRunsThemDoesNotOfferIt() {
        fine()
        assertNull(ui().servers!![0].terminal)
        val term = arch.copy(features = listOf("cbox", "term"))
        assertEquals("laptop", ui(term).servers!![0].terminal)
        assertTrue(ui(term).pc.canTerm)
        assertFalse("Arch without screen has no remote control", ui(term).pc.canControl)
        now += 60
        store.onServers(servers(row("laptop"), row("pi")))
        store.onPc(offline("pc"), "http://arch")
        assertNull(ui(term).servers!![0].terminal)
    }
}
