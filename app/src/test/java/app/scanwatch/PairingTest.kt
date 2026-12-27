package app.scanwatch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pairing and login against [MockWatch]. */
class PairingTest {
    private var saved: String? = null

    private fun session(watch: MockWatch, chunk: Int = 509) = WppSession(MockTransport(watch, chunk), timeoutMs = 200)
    private fun pair(watch: MockWatch) = Pairing.associate(session(watch), { saved = it })

    @Test
    fun resetWatchIsPaired() {
        val watch = MockWatch()
        val secret = pair(watch)

        assertEquals(listOf(Cmd.INITIAL_CONNECT, Cmd.ASSOCIATION_KEYS_SET, Cmd.SET_TIME, Cmd.SETUP_FINISHED), watch.received)
        assertTrue(watch.linked)
        assertEquals(secret, saved)
        assertEquals(secret, watch.secret)
        assertEquals(16, watch.time!!.size)
    }

    /** What every sync after pairing depends on: finding the watch, then logging in. */
    @Test
    fun pairedWatchIsRecognisedAndAcceptsLogin() {
        val watch = MockWatch()
        val secret = pair(watch)

        assertTrue(identityMatches(watch.advertisement(), secret.toByteArray()))
        assertFalse(identityMatches(watch.advertisement(), "another secret".toByteArray()))
        val s = session(watch)
        s.authenticate(secret)
        assertEquals(MockWatch.NAME, s.deviceName)
    }

    @Test
    fun linkedWatchKeepsTheSavedSecret() {
        assertThrows(AlreadyLinkedException::class.java) { pair(MockWatch(linked = true)) }
        assertNull(saved)
    }

    @Test
    fun otherRefusalsAreNotReportedAsLinked() {
        val e = assertThrows(WatchRejectedException::class.java) { pair(MockWatch(refuse = mapOf(Cmd.INITIAL_CONNECT to -1))) }
        assertEquals(-1L, e.code)
        assertNull(saved)
    }

    /** The watch may already be using the new secret when a later step fails, so it must not be lost. */
    @Test
    fun secretIsSavedWhenALaterStepFails() {
        for (cmd in listOf(Cmd.SET_TIME, Cmd.SETUP_FINISHED)) {
            saved = null
            val watch = MockWatch(refuse = mapOf(cmd to -2))
            assertThrows(WatchRejectedException::class.java) { pair(watch) }
            assertEquals("after $cmd", watch.secret, saved)
        }
    }

    @Test
    fun silentWatchTimesOut() {
        val e = assertThrows(WatchException::class.java) { pair(MockWatch(silentOn = setOf(Cmd.INITIAL_CONNECT))) }
        assertTrue(e.message!!, e.message!!.contains("Timed out"))
    }

    @Test
    fun wrongSecretIsReportedWithoutWaitingForATimeout() {
        val e = assertThrows(WatchException::class.java) { session(MockWatch(linked = true)).authenticate("wrong") }
        assertTrue(e.message!!, e.message!!.contains("refused the saved secret"))
    }

    @Test
    fun repliesSplitAcrossNotificationsAreReassembled() {
        val watch = MockWatch(linked = true)
        val s = session(watch, chunk = 8)
        s.authenticate(watch.secret)
        assertEquals(MockWatch.NAME, s.deviceName)
    }

    @Test
    fun syncRequestFromTheWatchIsAnsweredOnce() {
        val watch = MockWatch()
        val transport = MockTransport(watch)
        val s = WppSession(transport, timeoutMs = 200)
        transport.deliver(Frame(Cmd.SYNC_REQUEST or (1 shl 14)))
        s.request(Frame(Cmd.INITIAL_CONNECT))
        assertEquals(1, watch.syncReplies)
    }

    @Test
    fun generatedSecrets() {
        val s = Pairing.generateSecret()
        assertTrue(s, s.matches(Regex("[A-Za-z0-9]{32}")))
        assertNotEquals(s, Pairing.generateSecret())
    }

    @Test
    fun timeMatchesTheZone() {
        val b = timeTlv(java.time.ZoneId.of("Africa/Johannesburg")).buf()
        assertTrue(kotlin.math.abs(u32(b) - System.currentTimeMillis() / 1000) < 5)
        assertArrayEquals(intArrayOf(7200, 0, 7200), IntArray(3) { b.int })
    }
}
