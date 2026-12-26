package app.scanwatch

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class WatchOptionsTest {
    private fun hex(f: Frame) = f.encode().joinToString("") { "%02x".format(it) }

    /** Frame header (cmd, length), then one object (type, length, data), as Gadgetbridge lays them out. */
    @Test
    fun requestBytes() {
        assertEquals(
            listOf(
                "01011a0007" + "01210003" + "026672",
                "010112000a" + "01190006" + "000000020018",
                "010112000a" + "01190006" + "00000004001a",
                "01050a000c" + "05110008" + "0000000000001f40",
            ),
            WatchOptions("fr", metric = true, clock24 = true, stepGoal = 8000).requests().map { hex(it.second) },
        )
        val us = WatchOptions("en", metric = false, clock24 = false).requests().map { hex(it.second) }
        assertEquals("010112000a01190006000000020019", us[1])
        assertEquals("010112000a0119000600000004001b", us[2])
    }

    @Test
    fun defaultsFollowThePhone() {
        assertEquals(WatchOptions("fr", metric = true, clock24 = true), WatchOptions.fromPhone(Locale.forLanguageTag("fr-FR"), true))
        assertEquals(WatchOptions("en", metric = false, clock24 = false), WatchOptions.fromPhone(Locale.forLanguageTag("en-US"), false))
        assertEquals("en", WatchOptions.fromPhone(Locale.forLanguageTag("pt-BR"), true).language)
    }
}
