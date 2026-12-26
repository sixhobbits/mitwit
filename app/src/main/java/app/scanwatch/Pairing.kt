package app.scanwatch

import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Association of a fresh ScanWatch 2, without the Withings app and without any manual
 * key entry — the same flow the Withings app runs when it pairs a reset watch.
 *
 * Sequence (spec 4.1.5): INITIAL_CONNECT → SET_USER (a locally generated secret) →
 * SET_TIME → SETUP_FINISHED. The generated secret is then stored by the caller and used
 * by the regular [WatchClient.session] flow for every later connection, so the watch and
 * the phone share a key from the first sync onwards.
 *
 * A watch that is still linked to the Withings app refuses INITIAL_CONNECT with an error
 * (code -5 observed); [PairingException.alreadyAssociated] tells the caller to fall back
 * to the secret-extraction flow instead.
 */
class PairingException(message: String, val alreadyAssociated: Boolean = false) : Exception(message)

/**
 * Runs the association sequence over an already-connected [WppSession]. Returns the
 * generated secret, which the caller must persist (it replaces any previous one).
 */
object Pairing {

    /** 32-char secret, the same shape the Withings app uses, from a secure random source. */
    fun generateSecret(): String {
        val alphabet = ('a'..'z') + ('A'..'Z') + ('0'..'9')
        val rnd = SecureRandom()
        return ByteArray(32).joinToString("") { alphabet[rnd.nextInt(alphabet.size)].toString() }
    }

    /**
     * Associates the watch. Throws [PairingException] with [PairingException.alreadyAssociated]
     * set when the watch refuses INITIAL_CONNECT because it is still linked elsewhere.
     */
    fun associate(session: WppSession, log: (String) -> Unit = {}): String {
        val secret = generateSecret()

        // INITIAL_CONNECT: a fresh watch accepts it; an associated one refuses with an error.
        try {
            session.request(Frame(Cmd.INITIAL_CONNECT))
        } catch (e: WatchRejectedException) {
            if (e.command == Cmd.INITIAL_CONNECT) {
                throw PairingException(
                    "This watch is still linked to the Withings app. Unlink it there (or factory-reset it), " +
                        "then pair again — or paste its secret below.",
                    alreadyAssociated = true,
                )
            }
            throw e
        }
        log("Watch accepted INITIAL_CONNECT")

        // SET_USER with the generated secret, so future logins use the challenge flow.
        session.request(Frame(Cmd.SET_USER, listOf(
            Tlv(Obj.USER, ByteArray(0)),
            Tlv(Obj.USER_SECRET, lenPrefixed(secret.toByteArray())),
        )))
        log("Sent association secret")

        // SET_TIME, then SETUP_FINISHED to close the handshake. Time{utc u32, offset s32,
        // next DST change u32, offset after it s32}, all seconds (see WatchSettings.setTime).
        val now = java.time.Instant.now()
        val zone = java.time.ZoneId.systemDefault()
        val offset = zone.rules.getOffset(now).totalSeconds
        val next = zone.rules.nextTransition(now)
        val timeData = ByteBuffer.allocate(16)
            .putInt(now.epochSecond.toInt())
            .putInt(offset)
            .putInt(next?.instant?.epochSecond?.toInt() ?: 0)
            .putInt(next?.offsetAfter?.totalSeconds ?: offset)
            .array()
        session.request(Frame(Cmd.SET_TIME, listOf(Tlv(Obj.TIME, timeData))))
        log("Watch time set")

        session.request(Frame(Cmd.SETUP_FINISHED))
        log("Association complete")

        return secret
    }
}