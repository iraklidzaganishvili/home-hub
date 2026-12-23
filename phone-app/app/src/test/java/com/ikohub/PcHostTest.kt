package com.ikohub

import com.ikohub.claude.cboxError
import com.ikohub.claude.deliveryErrorText
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PcHostTest {
    private val win = "http://100.64.0.20:8791"
    private val arch = "http://100.64.0.21:8791"
    private val raw = HubConfig("http://100.64.0.10:8790", win, "tok", arch)

    @Test fun basesAreWindowsThenArchAndOneBaseMeansNoDualBoot() {
        assertEquals(listOf(win, arch), PcHost.bases(raw))
        assertEquals(listOf(win), PcHost.bases(HubConfig("g", win, "tok")))
        assertEquals(listOf(win), PcHost.bases(raw.copy(pcArch = win)))
    }

    @Test fun applyPointsPcAtTheBootedSideAndKeepsBothBases() {
        val onArch = PcHost.apply(raw, PcSide(arch, "pc-arch", listOf("cbox", "computer")))
        assertEquals(arch, onArch.pc)
        assertEquals(win, onArch.pcWindows)
        assertEquals(arch, onArch.pcArch)
        assertEquals(win, PcHost.apply(raw, PcSide(win, "pc", null)).pc)
        // No side yet, or a side from other settings: Windows, as before 1.17.0.
        assertEquals(win, PcHost.apply(raw, null).pc)
        assertEquals(win, PcHost.apply(raw, PcSide("http://100.64.0.9:8791", "pc-arch", null)).pc)
        // Applying twice is stable (a resolved config still carries the saved Windows base).
        assertEquals(arch, PcHost.apply(onArch, PcSide(arch, "pc-arch", null)).pc)
    }

    @Test fun aSideThatNoLongerFitsTheSettingsIsForgotten() = kotlinx.coroutines.runBlocking {
        val field = PcHost::class.java.getDeclaredField("_side").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val side = field.get(PcHost) as kotlinx.coroutines.flow.MutableStateFlow<PcSide?>
        side.value = PcSide(arch, "pc-arch", listOf("cbox", "computer"))
        // Arch URL cleared in Settings: no probe, and the old Arch side must not hide Windows' Control tab.
        PcHost.check(raw.copy(pcArch = ""))
        assertNull(PcHost.side.value)
    }

    @Test fun featuresGateOnlyWhenListed() {
        val archSide = PcSide(arch, "pc-arch", listOf("cbox", "computer"))
        assertTrue(archSide.has("computer"))
        assertFalse(archSide.has("screen"))
        assertFalse(archSide.has("term"))
        assertTrue(PcSide(win, null, null).has("screen"))
        assertEquals("Arch", archSide.os)
        assertEquals("Windows", PcSide(win, "pc", null).os)
    }

    @Test fun archRefusalsReadAsSentences() {
        for (code in listOf("pc_terminal_closed", "stopped_on_pc", "pc_command", "inbox_unavailable", "answer_on_pc",
                "state_moved", "pc_scrolling", "pc_synchronized", "pc_input_off", "computer_idle", "computer_read_only")) {
            val text = cboxError(409, JSONObject().put("error", code).toString())
            assertNotNull(code, text)
            assertFalse(code, text!!.contains('_'))
        }
        for (code in listOf("stopped_on_pc", "pc_command", "inbox_unavailable")) {
            assertFalse(code, deliveryErrorText(code).contains('_'))
        }
    }
}
