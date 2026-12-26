package app.scanwatch

import java.nio.ByteBuffer
import java.security.SecureRandom

/** The watch refused to start pairing because it's still linked to an account. */
class AlreadyLinkedException : WatchException(
    "This watch is still linked to the Withings app. Paste its secret on the Watch tab, or " +
        "factory-reset it and pair again (this erases data it hasn't synced).",
)

/**
 * Association of a reset ScanWatch 2 without the Withings app:
 * INITIAL_CONNECT → ASSOCIATION_KEYS_SET → SET_TIME → SETUP_FINISHED.
 *
 * One generated secret is used for both keys, as the Withings app does: the account key
 * (which later logins prove knowledge of) and the advertise key (which
 * [WatchClient.connect] recognises the watch by).
 *
 * No user profile is sent: Gadgetbridge finishes setup without one and only sends it on
 * later syncs. (A real ScanWatch 2 accepted the keys, then answered SET_USER with error -4,
 * but that request wrongly had object type 1282 instead of 1283, so it doesn't show whether
 * a correct one would be accepted here.)
 *
 * The object layouts come from tools/withings_secret.py and Gadgetbridge's Withings support.
 * The whole sequence has worked on one real ScanWatch 2, followed by a login and a sync.
 */
object Pairing {
    /** Error code of an INITIAL_CONNECT refused by a watch that's already linked. */
    private const val ALREADY_LINKED = -5L

    /** Stands in for the Withings account id; the watch expects one but its value isn't used here. */
    private const val USER_ID = 123456

    /** 32 characters, the same shape the Withings app uses. */
    fun generateSecret(): String {
        val alphabet = ('a'..'z') + ('A'..'Z') + ('0'..'9')
        val rnd = SecureRandom()
        return String(CharArray(32) { alphabet[rnd.nextInt(alphabet.size)] })
    }

    /**
     * Associates the watch and returns its new secret. [saveSecret] is called with it once the
     * watch has agreed to pair and before it's sent, so that if a later step fails the
     * phone still has the secret the watch may already be using.
     */
    fun associate(session: WppSession, saveSecret: (String) -> Unit, log: (String) -> Unit = {}): String {
        try {
            session.request(Frame(Cmd.INITIAL_CONNECT))
        } catch (e: WatchRejectedException) {
            throw if (e.code == ALREADY_LINKED) AlreadyLinkedException() else e
        }
        log("Watch agreed to pair")

        val secret = generateSecret()
        saveSecret(secret)
        val key = lenPrefixed(secret.toByteArray())

        session.request(Frame(Cmd.ASSOCIATION_KEYS_SET, listOf(
            Tlv(Obj.ACCOUNT_KEY, ByteBuffer.allocate(4).putInt(USER_ID).array() + key),
            Tlv(Obj.ADV_KEY, key),
        )))
        log("Keys sent")

        session.request(Frame(Cmd.SET_TIME, listOf(timeTlv())))
        log("Watch time set")

        session.request(Frame(Cmd.SETUP_FINISHED))
        log("Watch paired")
        return secret
    }
}
