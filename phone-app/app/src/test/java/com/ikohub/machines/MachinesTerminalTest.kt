package com.ikohub.machines

import com.ikohub.term.TermConsole
import com.ikohub.term.consoleAllowed
import com.ikohub.term.consoleFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Which machines get a Terminal button, and which console it lands on. */
class MachinesTerminalTest {
    private fun m(id: String) = Machine(id, id, "", online = true)

    @Test fun onlyLaptopPiAndPcHaveConsoles() {
        assertEquals("laptop", consoleTarget(m("laptop")))
        assertEquals("pi", consoleTarget(m("pi")))
        assertEquals("pc", consoleTarget(m("pc")))
        for (id in listOf("guest-arch", "arch", "guest", "GUEST-ARCH", "nas", "")) assertNull(id, consoleTarget(m(id)))
    }

    @Test fun gioArchIsNeverAllowedEvenAsAnInitialTarget() {
        for (id in listOf("guest-arch", "Arch", "GUEST")) assertFalse(id, consoleAllowed(id))
    }

    @Test fun reusesTheNewestRunningConsoleOnThatTarget() {
        val consoles = listOf(TermConsole("ct-1", "pi", 1.0), TermConsole("ct-2", "pc", 2.0), TermConsole("ct-3", "pi", 3.0))
        assertEquals("ct-3", consoleFor(consoles, "pi"))
        assertEquals("ct-2", consoleFor(consoles, "pc"))
        assertNull(consoleFor(consoles, "laptop"))
    }
}
