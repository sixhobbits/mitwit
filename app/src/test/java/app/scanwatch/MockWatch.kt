package app.scanwatch

import java.nio.ByteBuffer

/**
 * Watch-side state machine mirroring tools/mock_scanwatch2.py, for unit tests.
 *
 * It implements [MockWatchSide]: feed it a phone frame, get the watch's reply bytes back.
 * Used by [MockTransport] to drive a [WppSession] without any BLE hardware.
 */
class MockWatch(
    private val scenario: Scenario = Scenario.FRESH_PAIR,
    private val seed: Long = 42,
) : MockWatchSide {

    enum class Scenario { FRESH_PAIR, FRESH_PAIR_THEN_REAUTH, ALREADY_ASSOCIATED, REFUSE_PAIRING, SYNC_REQUEST_MIDWAY, DROP_MIDWAY, CHUNKED_FRAMES }
    enum class State { FRESH, ASSOCIATED, PAIRING_IN_PROGRESS }

    var state = State.FRESH
    var secret = "2EM5zNP37QzM00hmP6BFTD92nG15XwNd"
        private set
    var authenticated = false
        private set
    var setupDone = false
        private set
    var timeSet: ByteArray? = null
        private set
    var alarms = mutableListOf<Pair<Int, Int>>()
    var alarmEnabled = true
    var battery = 87

    private val rnd = java.util.Random(seed)
    private var challengeSent: ByteArray? = null
    private var dead = scenario == Scenario.DROP_MIDWAY

    init {
        // Mirror the Python mock: these scenarios start from a known state.
        if (scenario == Scenario.ALREADY_ASSOCIATED) state = State.ASSOCIATED
    }

    companion object {
        const val DEVICE_NAME = "ScanWatch 2"
        val DEVICE_MAC = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a.toByte(), 0xbc.toByte())
    }

    override fun step(frame: ByteArray): ByteArray? {
        if (dead) return null
        val f = Frame.decode(frame)
        val d = f.tlvs.associateBy({ it.type }, { it.data })

        if (f.channel == 1 && f.cmd == Cmd.SYNC_REQUEST) return encode(Cmd.SYNC_REQUEST or (1 shl 14), emptyList())

        return when (f.cmd) {
            Cmd.PROBE -> onProbe(d)
            Cmd.CHALLENGE -> onChallenge(d)
            Cmd.INITIAL_CONNECT -> onInitialConnect()
            Cmd.SYNC_OK -> encode(Cmd.SYNC_OK, emptyList())
            Cmd.SET_TIME -> { timeSet = d[Obj.TIME]; encode(Cmd.SET_TIME, emptyList()) }
            Cmd.BATTERY -> encode(Cmd.BATTERY, listOf(Tlv(Obj.BATTERY_STATUS, byteArrayOf(battery.toByte()))))
            Cmd.GET_ALARMS -> {
                val tl = mutableListOf<Tlv>()
                for ((h, m) in alarms) tl.add(Tlv(Obj.ALARM, byteArrayOf(h.toByte(), m.toByte(), 0, 0, 0, 0, 0)))
                tl.add(Tlv(Obj.NULL, ByteArray(0)))
                encode(Cmd.GET_ALARMS, tl)
            }
            Cmd.SET_ALARMS -> { alarms = parseAlarms(f.tlvs); encode(Cmd.SET_ALARMS, emptyList()) }
            Cmd.SET_ALARM_ENABLED -> { alarmEnabled = d[Obj.ALARM_STATUS]?.firstOrNull()?.toInt() != 0; encode(Cmd.SET_ALARM_ENABLED, emptyList()) }
            Cmd.SET_USER -> onSetUser(d)
            Cmd.SETUP_FINISHED -> onSetupFinished()
            else -> null
        }
    }

    private fun onProbe(d: Map<Int, ByteArray>): ByteArray {
        challengeSent = ByteArray(16).also { rnd.nextBytes(it) }
        val body = lenPrefixed(DEVICE_MAC) + lenPrefixed(challengeSent!!)
        return encode(Cmd.CHALLENGE, listOf(Tlv(Obj.PROBE_CHALLENGE, body)))
    }

    private fun onChallenge(d: Map<Int, ByteArray>): ByteArray {
        val respRaw = d[Obj.PROBE_CHALLENGE_RESPONSE] ?: ByteArray(0)
        val resp = if (respRaw.isNotEmpty()) respRaw.copyOfRange(1, respRaw.size) else ByteArray(0)
        if (state == State.FRESH) {
            state = State.PAIRING_IN_PROGRESS
        } else {
            val want = java.security.MessageDigest.getInstance("SHA1")
                .digest(challengeSent!! + DEVICE_MAC + secret.toByteArray())
            if (!resp.contentEquals(want)) return error(Cmd.CHALLENGE, -1)
        }
        val replyBody = ByteBuffer.allocate(4 + 1 + DEVICE_NAME.length)
            .putInt(0).put(DEVICE_NAME.length.toByte()).put(DEVICE_NAME.toByteArray()).array()
        authenticated = true
        return encode(Cmd.PROBE, listOf(Tlv(Obj.PROBE_REPLY, replyBody)))
    }

    private fun onInitialConnect(): ByteArray {
        if (authenticated) return encode(Cmd.INITIAL_CONNECT, emptyList())
        if (state == State.FRESH) {
            if (scenario == Scenario.REFUSE_PAIRING) return error(Cmd.INITIAL_CONNECT, -5)
            state = State.PAIRING_IN_PROGRESS
            return encode(Cmd.INITIAL_CONNECT, emptyList())
        }
        return error(Cmd.INITIAL_CONNECT, -5)
    }

    private fun onSetUser(d: Map<Int, ByteArray>): ByteArray {
        d[Obj.USER_SECRET]?.let { secret = String(it.copyOfRange(1, it.size), Charsets.UTF_8) }
        return encode(Cmd.SET_USER, emptyList())
    }

    private fun onSetupFinished(): ByteArray {
        if (state == State.PAIRING_IN_PROGRESS) {
            state = State.ASSOCIATED
            setupDone = true
            return encode(Cmd.SETUP_FINISHED, emptyList())
        }
        return error(Cmd.SETUP_FINISHED, -5)
    }

    private fun error(cmd: Int, code: Int) =
        encode(Cmd.ERROR, listOf(Tlv(Obj.CMD_ERROR, ByteBuffer.allocate(6).putShort(cmd.toShort()).putInt(code).array())))

    private fun parseAlarms(tlvs: List<Tlv>): MutableList<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        for (t in tlvs) if (t.type == Obj.ALARM && t.data.size >= 2) out.add(t.data[0].toInt() to t.data[1].toInt())
        return out
    }

    private fun encode(cmd: Int, tlvs: List<Tlv>): ByteArray {
        val payload = java.io.ByteArrayOutputStream()
        for (t in tlvs) {
            payload.write(t.type ushr 8); payload.write(t.type)
            payload.write(t.data.size ushr 8); payload.write(t.data.size)
            payload.write(t.data)
        }
        val p = payload.toByteArray()
        return ByteBuffer.allocate(5 + p.size).put(1).putShort(cmd.toShort()).putShort(p.size.toShort()).put(p).array()
    }
}