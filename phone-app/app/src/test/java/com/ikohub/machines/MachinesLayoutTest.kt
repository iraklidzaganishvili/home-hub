package com.ikohub.machines

import org.junit.Assert.*
import org.junit.Test

class MachinesLayoutTest {
    private fun svc(name: String, state: String = "active", sub: String = "running", since: Long? = null) =
        Service(name, name, "", state == "active", state, sub, since)

    private fun stats(cpu: Double? = 20.0, cores: Int? = 8, disks: List<Disk> = emptyList(), temps: List<Temp> = emptyList()) =
        Stats(uptimeS = null, load = emptyList(), cores = cores, cpuPct = cpu, memory = null, swap = null, swapLabel = "Swap",
            disks = disks, temps = temps, gpu = null, network = null, os = null, kernel = null, topCpu = emptyList(), topMem = emptyList())

    @Test fun formatsUnitsConsistently() {
        assertEquals("0%", wholePct(0.001))
        assertEquals("50%", wholePct(0.499))
        assertEquals("100%", wholePct(1.7))
        assertEquals("46 °C", formatTemp(45.6))
        assertEquals("7.5 / 15.4 GB", formatUsed(8089526272, 16485613568))
        assertEquals("512 MB / 2.0 GB", formatUsed(512L shl 20, 2L shl 30))
        assertEquals(Tone.Normal, levelTone(0.5))
        assertEquals(Tone.Warn, levelTone(0.8))
        assertEquals(Tone.Bad, levelTone(0.95))
        assertEquals(Tone.Warn, tempTone(72.0))
        assertEquals(Tone.Bad, tempTone(90.0))
    }

    @Test fun fewServicesShowAllProblemsFirst() {
        val s = servicesSection(listOf(svc("b"), svc("x", "failed", "failed"), svc("a", "inactive", "dead")), now = 100)!!
        assertEquals(listOf("x", "a", "b"), s.rows.map { (it as StatusItem).title })
        assertEquals(listOf(Tone.Bad, Tone.Idle, Tone.Ok), s.rows.map { (it as StatusItem).tone })
        assertEquals("1/3 up", s.summary)
        assertEquals(Tone.Bad, s.summaryTone)
        assertTrue(s.folded.isEmpty())
    }

    @Test fun manyServicesFoldTheHealthyOnes() {
        val list = (1..6).map { svc("s$it", since = 40) } + svc("dead", "failed", "failed")
        val s = servicesSection(list, now = 100)!!
        assertEquals(listOf(StatusItem("dead", "failed", Tone.Bad)), s.rows)
        assertEquals(6, s.folded.size)
        assertEquals("6 running", s.foldLabel)
        assertEquals(StatusItem("s1", "up 1m", Tone.Ok), s.folded.first())
        assertEquals(StatusItem("t", "active, for 1m", Tone.Ok), servicesSection(listOf(svc("t", sub = "", since = 40)), 100)!!.rows[0])
        assertNull(servicesSection(emptyList(), 0))
    }

    @Test fun containersStoppedFirst() {
        val s = containersSection(listOf(Container("web", "running", "Up 3 days"), Container("db", "exited", "")))!!
        assertEquals(listOf(StatusItem("db", "exited", Tone.Idle), StatusItem("web", "Up 3 days", Tone.Ok)), s.rows)
        assertEquals("1/2 running", s.summary)
    }

    @Test fun headStatsSkipUnknownsAndProcessesStartFolded() {
        assertEquals(listOf("CPU"), headStats(stats()).map { it.label })
        assertTrue(headStats(stats(cpu = null)).isEmpty())
        val m = Machine("m", "m", "", online = true, stats = stats(
            disks = listOf(Disk("/home", 100, 10, 90), Disk("/", 100, 50, 50)),
            temps = listOf(Temp("a", 40.0), Temp("b", 80.0), Temp("a", 41.0))).copy(
            topCpu = listOf(Proc(1, "chrome", "", 1L shl 30, 49.0, 3))))
        val sections = detailSections(m, 0)
        val hw = sections.first { it.title == "Hardware" }.rows
        assertEquals(MeterRow("CPU", "8 cores", 0.2), hw[0])
        assertEquals(listOf(Chip("b 80 °C", Tone.Warn), Chip("a 40 °C", Tone.Normal)), (hw[1] as ChipsRow).chips)
        val storage = sections.first { it.title == "Storage" }
        assertEquals(listOf("/", "/home"), storage.rows.map { (it as MeterRow).label })
        assertEquals("140 B free", storage.summary)
        val procs = sections.first { it.title == "Top processes" }
        assertTrue(procs.rows.isEmpty())
        assertEquals(listOf(SubHeading("By CPU"), ListRow("chrome ×3", "49%   1.0 GB")), procs.folded)
        // No stats: only what is known, no empty sections.
        assertTrue(detailSections(Machine("x", "x", "", online = true), 0).isEmpty())
    }
}
