package com.ikohub.machines

import com.ikohub.HubConfig
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class MachinesDataTest {
    // Trimmed from a real /api/machines answer (2026-11-21).
    private val servers = """{"probedAt":1795300000,"machines":[
      {"id":"laptop","name":"laptop","role":"Home server","online":true,
       "stats":{"uptimeS":3720624,"load":[2.24,1.15,0.82],"cores":8,"cpuPct":10.8,
         "memory":{"total":16485613568,"used":8089526272},"swap":{"total":17179148288,"used":8524034048},
         "disks":[{"mount":"/","total":484000000000,"used":141000000000,"free":320000000000}],
         "temps":[{"label":"B0D4","c":45.1},{"label":"CPU","c":45.0}],
         "network":{"tailnetIp":"100.64.0.10","lanIp":"192.168.1.50","interfaces":[],"rxBps":8433,"txBps":165235},
         "os":"Debian GNU/Linux 13 (trixie)","kernel":"6.12.111+deb13-amd64",
         "topCpu":[{"pid":10,"user":"u","rss":662700032,"name":"chrome","cpuPct":49.0}],
         "topMem":[{"pid":10,"user":"u","rss":662700032,"name":"chrome","cpuPct":49.0}]},
       "services":[{"id":"hub-api.service","name":"hub-api","description":"x","active":true,"state":"active","sub":"running","since":1795243219},
                   {"id":"backup.timer","name":"backup.timer","active":false,"state":"failed","sub":"failed","since":null}],
       "containers":[]},
      {"id":"pi","name":"pi","role":"Raspberry Pi · storage","online":false,"error":"timed out"}
    ]}"""

    private val sysinfo = """{"id":"pc","name":"pc","host":"HOMEPC","role":"Your PC","online":true,
      "stats":{"uptimeS":7200,"load":[],"cores":24,"cpuPct":3.5,
        "memory":{"total":34359738368,"used":8589934592},"swap":{"total":42949672960,"used":10737418240},"swapLabel":"Commit",
        "disks":[{"mount":"D:","total":2000,"used":100,"free":1900},{"mount":"C:","total":1000,"used":600,"free":400}],
        "temps":[{"label":"GPU","c":50.0}],
        "gpu":{"name":"NVIDIA GeForce RTX 3080","tempC":50.0,"utilPct":3.0,"memUsed":1073741824,"memTotal":10737418240},
        "network":{"tailnetIp":"100.64.0.20","interfaces":[]},"os":"Windows",
        "topCpu":[{"pid":4,"user":"","rss":1000,"name":"chrome.exe","cpuPct":2.5,"count":25}],"topMem":[]},
      "services":[{"id":"pc-agent","name":"pc-agent","active":true,"state":"active","sub":"running","since":1795290000},
                  {"id":"view","name":"Remote view","active":false,"state":"inactive","sub":"idle","since":null}],
      "containers":[]}"""

    @Test fun parsesServerMachines() {
        val machines = parseMachines(servers)
        assertEquals(listOf("laptop", "pi"), machines.map { it.id })
        val laptop = machines[0]
        val stats = laptop.stats!!
        assertTrue(laptop.online)
        assertEquals(3720624L, stats.uptimeS)
        assertEquals(listOf(2.24, 1.15, 0.82), stats.load)
        assertEquals(10.8, stats.cpuPct!!, 0.0)
        assertEquals(49, stats.memory!!.percent)
        assertEquals("Swap", stats.swapLabel)
        assertEquals("/", stats.mainDisk!!.mount)
        assertEquals("B0D4", stats.maxTemp!!.label)
        assertEquals(165235L, stats.network!!.txBps)
        assertEquals("chrome", stats.topCpu.single().name)
        assertEquals(1795243219L, laptop.services[0].since)
        assertTrue(laptop.services[1].failed)
        assertNull(laptop.services[1].since)
        val pi = machines[1]
        assertFalse(pi.online)
        assertEquals("timed out", pi.error)
        assertNull(pi.stats)
    }

    @Test fun parsesCompSysinfo() {
        val pc = parsePc(sysinfo)
        val stats = pc.stats!!
        assertEquals("pc", pc.id)
        assertEquals("Commit", stats.swapLabel)
        assertEquals("C:", stats.mainDisk!!.mount)
        assertEquals("NVIDIA GeForce RTX 3080", stats.gpu!!.name)
        assertEquals(25, stats.topCpu.single().count)
        assertTrue(stats.load.isEmpty())
        assertFalse(pc.limited)
        assertEquals("Remote view", pc.services[1].name)
        assertEquals("idle", pc.services[1].sub)
    }

    @Test fun toleratesJunkAndMissingFields() {
        val m = parseMachine(org.json.JSONObject("""{"id":"x","stats":{"cpuPct":250,"memory":{"total":0,"used":5},
            "disks":[{"mount":"/","total":-1},{"total":5}],"temps":[{"label":"a"}],"topMem":[{"rss":5}]},
            "services":[{"name":"no id"}]}"""))!!
        assertEquals("x", m.name)
        assertFalse(m.online)
        assertEquals(100.0, m.stats!!.cpuPct!!, 0.0)
        assertNull(m.stats!!.memory)
        assertTrue(m.stats!!.disks.isEmpty())
        assertTrue(m.stats!!.temps.isEmpty())
        assertTrue(m.stats!!.topMem.isEmpty())
        assertTrue(m.services.isEmpty())
        assertNull(parseMachine(org.json.JSONObject("{}")))
    }

    @Test fun pcFallsBackToHealth() {
        val pc = pcFromHealth("""{"ok":true,"host":"HOMEPC","w":2560,"h":1440}""")
        assertTrue(pc.online)
        assertTrue(pc.limited)
        assertNull(pc.stats)
        assertEquals("Your PC · HOMEPC", pc.role)
    }

    @Test fun mergeKeepsOrderAndMarksStaleOnFailure() {
        val pc = offline("pc", "asleep or offline")
        val first = merge(emptyList(), Result.success(parseMachines(servers).reversed()), pc)
        assertEquals(listOf("laptop", "pi", "pc"), first.map { it.id })
        assertFalse(first[0].stale)

        val failed = merge(first, Result.failure(IOException("Server returned HTTP 502.")), pc)
        assertEquals(listOf("laptop", "pi", "pc"), failed.map { it.id })
        assertTrue("online machine keeps last numbers", failed[0].stale)
        assertNotNull(failed[0].stats)
        assertFalse("offline one stays offline", failed[1].online)
        assertFalse(failed[1].stale)

        val cold = merge(emptyList(), Result.failure(IOException("boom")), pc)
        assertTrue(cold.take(2).all { !it.online && it.error == "boom" })

        val missing = merge(emptyList(), Result.success(listOf(parseMachines(servers)[0])), pc)
        assertEquals("not reported", missing[1].error)
    }

    @Test fun formatsNumbers() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("15.4 GB", formatBytes(16485613568))
        assertEquals("451 GB", formatBytes(484000000000))
        assertEquals("161 KB/s", formatRate(165235))
        assertEquals("43d 1h", formatUptime(3720624))
        assertEquals("2h 0m", formatUptime(7200))
        assertEquals("5m", formatUptime(300))
        assertEquals("3.5%", formatPct(3.5))
        assertEquals("49%", formatPct(49.0))
        assertEquals("2.24 1.15 0.82", formatLoad(listOf(2.24, 1.15, 0.82)))
    }

    @Test fun issueLineOnlyFlagsWhatNeedsALook() {
        val machines = parseMachines(servers)
        assertEquals("backup.timer failed" to Tone.Bad, issueLine(machines[0]))
        assertEquals("Not reachable: timed out" to Tone.Bad, issueLine(machines[1]))
        // pc's idle remote view is stopped by design: not an issue.
        assertNull(issueLine(parsePc(sysinfo)))
        val healthy = machines[0].copy(services = machines[0].services.take(1))
        assertNull(issueLine(healthy))
        assertEquals("Refresh failed: boom" to Tone.Warn, issueLine(healthy.copy(stale = true, error = "boom")))
        assertEquals(Tone.Idle, issueLine(pcFromHealth("{}"))?.second)
    }

    @Test fun cardsFromRealAnswersGroupIntoSections() {
        val laptop = parseMachines(servers)[0]
        assertEquals(listOf("CPU" to "11%", "RAM" to "49%", "Disk" to "29%"), headStats(laptop.stats!!).map { it.label to it.value })
        assertEquals("up 43d 1h", headerStatus(laptop))
        assertEquals("offline", headerStatus(parseMachines(servers)[1]))
        val sections = detailSections(laptop, now = 1795300000)
        assertEquals(listOf("Status", "Hardware", "Storage", "Network", "Services", "Top processes"), sections.map { it.title })
        val hardware = sections.first { it.title == "Hardware" }.rows
        assertEquals(MeterRow("Memory", "7.5 / 15.4 GB", 8089526272.0 / 16485613568), hardware[1])
        assertEquals("Temps", (hardware.last() as ChipsRow).label)

        val pc = parsePc(sysinfo)
        val storage = detailSections(pc, 1795300000).first { it.title == "Storage" }
        assertEquals(listOf("C:", "D:"), storage.rows.map { (it as MeterRow).label })
        val pcHw = detailSections(pc, 1795300000).first { it.title == "Hardware" }.rows
        assertTrue(pcHw.contains(InfoRow("GPU", "NVIDIA GeForce RTX 3080")))
        assertTrue(pcHw.any { it is MeterRow && it.label == "Commit" })
        // GPU temp appears once even though it is in both temps and gpu.
        assertEquals(listOf("GPU 50 °C"), (pcHw.last() as ChipsRow).chips.map { it.text })
    }

    @Test fun requestsHitTheRightEndpointsWithBearer() {
        val api = MachinesApi(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token"))
        val servers = api.serversRequest()
        assertEquals("http://100.64.0.10:8790/api/machines", servers.url.toString())
        assertEquals("Bearer test-token", servers.header("Authorization"))
        assertEquals("GET", servers.method)
        assertEquals("http://100.64.0.20:8791/api/sysinfo", api.sysinfoRequest().url.toString())
        assertEquals("http://100.64.0.20:8791/api/health", api.healthRequest().url.toString())
    }
}
