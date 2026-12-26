package app.scanwatch

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The WPP request/response layer, decoupled from BLE so it can be unit-tested against
 * [MockTransport] (and against the Python mock in tools/mock_scanwatch2.py).
 *
 * [WatchClient] supplies a [BleTransport] in production; tests supply an in-memory one
 * backed by the watch state machine. Everything above the byte level (commands, TLVs,
 * the challenge exchange, the association sequence) lives here.
 */
class WppSession(
    private val transport: Transport,
    private val log: (String) -> Unit = {},
) {
    private val frames = LinkedBlockingQueue<Frame>()
    private val assembler = FrameAssembler { frames.put(it) }

    var deviceName = ""
        private set

    init {
        transport.onFrame = { assembler.feed(it) }
    }

    fun send(frame: Frame) {
        transport.send(frame.encode())
    }

    /** Next frame for [cmd]; answers watch-initiated sync requests and skips unrelated frames. */
    fun nextFrame(cmd: Int, timeoutMs: Long = 20000): Frame {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw WatchException("Timed out waiting for reply to $cmd")
            val f = frames.poll(left, TimeUnit.MILLISECONDS) ?: continue
            if (f.channel == 1 && f.cmd == Cmd.SYNC_REQUEST) {
                send(Frame((1 shl 14) or Cmd.SYNC_REQUEST))
                continue
            }
            if (f.channel != 0) continue
            if (f.cmd == cmd) return f
            if (f.cmd == Cmd.ERROR) {
                val e = f.first(Obj.CMD_ERROR)?.buf()
                if (e != null && u16(e) == cmd) throw WatchRejectedException(cmd, e.int.toLong())
            }
        }
    }

    /** Sends a request and returns the single reply frame. */
    fun request(frame: Frame): Frame {
        send(frame)
        return nextFrame(frame.cmd)
    }

    /** Sends a request whose reply is a list of frames terminated by a Null TLV. */
    fun requestList(frame: Frame): List<Frame> {
        send(frame)
        val out = ArrayList<Frame>()
        while (true) {
            val f = nextFrame(frame.cmd)
            out.add(f)
            if (f.has(Obj.NULL)) return out
        }
    }

    /**
     * Probe and mutual challenge. The watch proves the phone knows the association
     * secret with SHA1(challenge || mac || secret). We also send the watch a challenge,
     * as the Withings app does, but don't need to check its answer.
     */
    fun authenticate(secret: String) {
        val appProbe = java.nio.ByteBuffer.allocate(6).put(1).put(1).putInt(202611020).array()
        send(Frame(Cmd.PROBE, listOf(Tlv(Obj.APP_PROBE, appProbe), Tlv(2344, byteArrayOf(0x00, 0x25)))))

        val challengeFrame = nextFrame(Cmd.CHALLENGE)
        val cb = challengeFrame.first(Obj.PROBE_CHALLENGE)?.buf()
            ?: throw WatchException("Watch sent no challenge")
        val mac = cb.readLenPrefixed()
        val challenge = cb.readLenPrefixed()
        val answer = java.security.MessageDigest.getInstance("SHA1").digest(challenge + mac + secret.toByteArray())

        val ours = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        send(Frame(Cmd.CHALLENGE, listOf(
            Tlv(Obj.PROBE_CHALLENGE_RESPONSE, lenPrefixed(answer)),
            Tlv(Obj.PROBE_CHALLENGE, lenPrefixed(mac) + lenPrefixed(ours)),
        )))

        val reply = nextFrame(Cmd.PROBE)
        val pr = reply.first(Obj.PROBE_REPLY)?.buf() ?: throw WatchException("Authentication failed: no probe reply")
        pr.int
        deviceName = String(pr.readLenPrefixed())
        log("Authenticated with $deviceName")

        request(Frame(Cmd.INITIAL_CONNECT))
    }
}

/** Byte-level transport. [onFrame] is called with each received chunk; [send] writes one chunk. */
interface Transport {
    var onFrame: ((ByteArray) -> Unit)?
    fun send(bytes: ByteArray)
    fun close()
}

/** In-memory transport for tests: pairs a [WppSession] with a watch state machine. */
class MockTransport(private val watch: MockWatchSide) : Transport {
    override var onFrame: ((ByteArray) -> Unit)? = null

    override fun send(bytes: ByteArray) {
        // Reassemble into frames, feed each to the watch, push replies back.
        pending += bytes
        while (true) {
            val frame = extractFrame(pending) ?: break
            pending = pending.drop(frame.size).toByteArray()
            val reply = watch.step(frame) ?: continue
            onFrame?.invoke(reply)
        }
    }

    override fun close() {}

    private var pending = ByteArray(0)

    private fun extractFrame(b: ByteArray): ByteArray? {
        if (b.size < 5 || b[0] != 1.toByte()) return null
        val need = 5 + (((b[3].toInt() and 0xFF) shl 8) or (b[4].toInt() and 0xFF))
        return if (b.size >= need) b.copyOf(need) else null
    }
}

/** Minimal watch side for [MockTransport]: step(frame) -> reply bytes or null. */
interface MockWatchSide {
    fun step(frame: ByteArray): ByteArray?
}