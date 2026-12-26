package app.scanwatch

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * The watch's side of pairing and login, as far as it's understood: a simulation for unit
 * tests, not proof of what a real watch accepts.
 *
 * [refuse] maps a command to the error code to answer it with; [silentOn] commands get no answer.
 */
class MockWatch(
    var linked: Boolean = false,
    private val refuse: Map<Int, Int> = emptyMap(),
    private val silentOn: Set<Int> = emptySet(),
) {
    /** What login checks against. */
    var secret = "2EM5zNP37QzM00hmP6BFTD92nG15XwNd"
        private set
    /** What the watch identifies itself with when advertising. */
    var advKey = ""
        private set
    var time: ByteArray? = null
        private set
    /** Commands received, in order. */
    val received = ArrayList<Int>()
    /** Hand and movement of each move command. */
    val handMoves = ArrayList<Pair<Int, Int>>()
    /** Replies the phone sent to sync requests from the watch. */
    var syncReplies = 0
        private set

    private val challenge = ByteArray(16) { (it * 7).toByte() }
    private var loggedIn = false
    private var pairing = false

    /** The watch's reply to one phone frame, or null if it doesn't answer. */
    fun step(f: Frame): Frame? {
        if (f.channel == 1) {
            if (f.cmd == Cmd.SYNC_REQUEST) syncReplies++
            return null
        }
        received.add(f.cmd)
        if (f.cmd in silentOn) return null
        refuse[f.cmd]?.let { return error(f.cmd, it) }
        return when (f.cmd) {
            Cmd.PROBE -> Frame(Cmd.CHALLENGE, listOf(Tlv(Obj.PROBE_CHALLENGE, lenPrefixed(MAC) + lenPrefixed(challenge))))
            Cmd.CHALLENGE -> {
                val want = MessageDigest.getInstance("SHA1").digest(challenge + MAC + secret.toByteArray())
                if (!f.first(Obj.PROBE_CHALLENGE_RESPONSE)!!.buf().readLenPrefixed().contentEquals(want)) return error(f.cmd, -1)
                loggedIn = true
                Frame(Cmd.PROBE, listOf(Tlv(Obj.PROBE_REPLY, ByteArray(4) + lenPrefixed(NAME.toByteArray()))))
            }
            Cmd.INITIAL_CONNECT -> {
                if (linked && !loggedIn) return error(f.cmd, -5)
                pairing = !linked
                Frame(f.cmd)
            }
            Cmd.ASSOCIATION_KEYS_SET -> ifPairing(f) {
                secret = String(f.first(Obj.ACCOUNT_KEY)!!.buf().apply { int }.readLenPrefixed())
                advKey = String(f.first(Obj.ADV_KEY)!!.buf().readLenPrefixed())
            }
            Cmd.SET_TIME -> { time = f.first(Obj.TIME)!!.data; Frame(f.cmd) }
            Cmd.SETUP_FINISHED -> ifPairing(f) { linked = true; pairing = false }
            Cmd.START_HANDS, Cmd.STOP_HANDS -> Frame(f.cmd)
            Cmd.MOVE_HAND -> { handMoves.add(f.first(Obj.MOVE_HAND)!!.buf().let { u8(it) to it.short.toInt() }); null }
            else -> null
        }
    }

    private fun ifPairing(f: Frame, action: () -> Unit): Frame {
        if (!pairing) return error(f.cmd, -5)
        action()
        return Frame(f.cmd)
    }

    /** FD77 service data as the watch would advertise it with its current [advKey]. */
    fun advertisement(): ByteArray {
        val salt = byteArrayOf(0xA1.toByte(), 0xB2.toByte())
        val key = advKey.toByteArray()
        val d = MessageDigest.getInstance("SHA1").digest(ByteArray(key.size) { (key[it].toInt() xor salt[it % 2].toInt()).toByte() })
        val hash = ByteArray(2)
        for (i in d.indices) hash[i % 2] = (hash[i % 2].toInt() xor d[i].toInt()).toByte()
        return byteArrayOf(1, 2, 0x34) + salt + hash
    }

    private fun error(cmd: Int, code: Int) =
        Frame(Cmd.ERROR, listOf(Tlv(Obj.CMD_ERROR, ByteBuffer.allocate(6).putShort(cmd.toShort()).putInt(code).array())))

    companion object {
        const val NAME = "ScanWatch 2"
        val MAC = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a.toByte(), 0xbc.toByte())
    }
}

/** Connects a [WppSession] to [watch] in memory, delivering replies in pieces of at most [chunk] bytes. */
class MockTransport(private val watch: MockWatch, private val chunk: Int = 509) : Transport {
    override var onReceive: ((ByteArray) -> Unit)? = null

    override fun send(bytes: ByteArray) {
        watch.step(Frame.decode(bytes))?.let { deliver(it) }
    }

    fun deliver(frame: Frame) = frame.encode().toList().chunked(chunk).forEach { onReceive?.invoke(it.toByteArray()) }
}
