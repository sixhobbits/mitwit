package app.scanwatch

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * A watch alarm. [days] uses the watch's bits (bit 0 = Sunday … bit 6 = Saturday);
 * 0 means it rings once, at the next [hour]:[minute]. [smartWake] is the smart-wake
 * window in minutes (0 = off) and is kept as the watch reports it.
 */
data class Alarm(
    val hour: Int,
    val minute: Int,
    val days: Int = 0,
    val enabled: Boolean = true,
    val smartWake: Int = 0,
    val name: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("h", hour).put("m", minute).put("days", days).put("on", enabled).put("smart", smartWake).put("name", name)

    companion object {
        fun fromJson(o: JSONObject) =
            Alarm(o.getInt("h"), o.getInt("m"), o.optInt("days"), o.optBoolean("on", true), o.optInt("smart"), o.optString("name"))

        fun listToJson(alarms: List<Alarm>) = JSONArray(alarms.map { it.toJson() }).toString()

        fun listFromJson(s: String): List<Alarm> {
            val a = JSONArray(s)
            return List(a.length()) { fromJson(a.getJSONObject(it)) }
        }
    }
}

/**
 * Time{utc u32, utc offset s32, next DST change u32, offset after it s32}, all seconds.
 * Zones without DST send 0 for the change and the current offset after it.
 */
internal fun timeTlv(zone: ZoneId = ZoneId.systemDefault()): Tlv {
    val now = Instant.now()
    val offset = zone.rules.getOffset(now).totalSeconds
    val next = zone.rules.nextTransition(now)
    return Tlv(Obj.TIME, ByteBuffer.allocate(16)
        .putInt(now.epochSecond.toInt())
        .putInt(offset)
        .putInt(next?.instant?.epochSecond?.toInt() ?: 0)
        .putInt(next?.offsetAfter?.totalSeconds ?: offset)
        .array())
}

/**
 * Display and goal settings, sent to the watch together. The watch isn't known to report
 * them, so the app remembers the last ones it saved. [language] is one of [LANGUAGES].
 */
data class WatchOptions(val language: String, val metric: Boolean, val clock24: Boolean, val stepGoal: Int = DEFAULT_GOAL) {

    /** The request for each setting, with the name to report it by. Formats follow Gadgetbridge. */
    fun requests(): List<Pair<String, Frame>> = listOf(
        "language" to Frame(Cmd.SET_LOCALE, listOf(Tlv(Obj.LOCALE, lenPrefixed(language.toByteArray())))),
        "distance unit" to unit(UNIT_DISTANCE, if (metric) KM else MILES),
        "clock format" to unit(UNIT_CLOCK, if (clock24) H24 else H12),
        "step goal" to Frame(Cmd.SET_GOAL, listOf(Tlv(Obj.GOAL, ByteBuffer.allocate(8).putInt(GOAL_STEPS).putInt(stepGoal).array()))),
    )

    /** UserUnit{u16 0, u16 what, u16 unit}. */
    private fun unit(what: Int, unit: Int) = Frame(Cmd.SET_UNIT, listOf(
        Tlv(Obj.UNIT, ByteBuffer.allocate(6).putShort(0).putShort(what.toShort()).putShort(unit.toShort()).array()),
    ))

    fun toJson(): String = JSONObject()
        .put("language", language).put("metric", metric).put("clock24", clock24).put("stepGoal", stepGoal).toString()

    companion object {
        const val DEFAULT_GOAL = 10_000
        val GOALS = 1_000..50_000
        /** Languages Gadgetbridge offers for these watches. */
        val LANGUAGES = listOf("en", "fr", "de", "es", "it")
        private val MILES_COUNTRIES = setOf("US", "GB", "LR", "MM")

        private const val UNIT_DISTANCE = 2
        private const val UNIT_CLOCK = 4
        private const val KM = 24
        private const val MILES = 25
        private const val H24 = 26
        private const val H12 = 27
        private const val GOAL_STEPS = 0

        /** What the phone uses; English if the watch doesn't have the phone's language. */
        fun fromPhone(locale: java.util.Locale, clock24: Boolean) = WatchOptions(
            locale.language.takeIf { it in LANGUAGES } ?: "en", locale.country !in MILES_COUNTRIES, clock24,
        )

        fun fromJson(s: String): WatchOptions = JSONObject(s).let {
            WatchOptions(it.getString("language"), it.getBoolean("metric"), it.getBoolean("clock24"), it.getInt("stepGoal"))
        }
    }
}

/** A question to the user while aligning the hands. */
enum class HandStep { CHECK, HOUR, MINUTE, ACTIVITY }

enum class HandAnswer { YES, NO, CANCEL }

/**
 * Aligns the watch's hands. The watch turns them to where it believes noon (100% for the
 * activity hand) is; if that looks wrong, the user turns each hand there with the crown.
 *
 * [ask] blocks until the user answers: [HandStep.CHECK] asks whether all hands are in place,
 * the others whether that hand now is. Returns false if the user cancelled. The commands
 * follow Gadgetbridge. The watch always gets the stop command, so it goes back to showing the time.
 */
fun alignHands(session: WppSession, ask: (HandStep) -> HandAnswer): Boolean {
    // MoveHand{u8 hand, s16 movement}. Not waited for, as it isn't known whether the watch replies.
    fun move(hand: Int, by: Int) = session.send(Frame(Cmd.MOVE_HAND, listOf(
        Tlv(Obj.MOVE_HAND, ByteBuffer.allocate(3).put(hand.toByte()).putShort(by.toShort()).array()),
    )))

    session.request(Frame(Cmd.START_HANDS))
    try {
        when (ask(HandStep.CHECK)) {
            HandAnswer.YES -> return true
            HandAnswer.CANCEL -> return false
            HandAnswer.NO -> {}
        }
        for ((step, hand) in listOf(HandStep.HOUR to 1, HandStep.MINUTE to 0, HandStep.ACTIVITY to 2)) {
            move(hand, 1) // The smallest move: it makes the crown control this hand.
            if (ask(step) != HandAnswer.YES) return false
            move(hand, 0) // Registers the current position as noon.
        }
        return true
    } finally {
        session.request(Frame(Cmd.STOP_HANDS))
    }
}

/** Commands that change the watch: clock, alarms and [WatchOptions]. Call inside [WatchClient.session]. */
class WatchSettings(private val client: WatchClient, private val log: (String) -> Unit) {

    fun setTime(zone: ZoneId = ZoneId.systemDefault()) {
        client.request(Frame(Cmd.SET_TIME, listOf(timeTlv(zone))))
        log("Watch time set")
    }

    /** Sends every setting, going on if the watch refuses one. Returns the names of those refused. */
    fun writeOptions(options: WatchOptions): List<String> = options.requests().mapNotNull { (name, frame) ->
        try {
            client.request(frame)
            log("Saved $name")
            null
        } catch (e: WatchRejectedException) {
            log("The watch refused the $name (error ${e.code})")
            name
        }
    }

    /** Reply: Alarm TLVs {hour, minute, flags, day, month, year-2000, smart-wake minutes}, each optionally followed by an AlarmName. */
    fun readAlarms(): List<Alarm> {
        val out = ArrayList<Alarm>()
        for (t in client.request(Frame(Cmd.GET_ALARMS)).tlvs) {
            val b = t.buf()
            when (t.type) {
                Obj.ALARM -> if (t.data.size >= 7) {
                    val hour = u8(b); val minute = u8(b); val flags = u8(b)
                    repeat(3) { u8(b) }
                    out.add(Alarm(hour, minute, flags and 0x7F, (flags and 0x80) != 0, u8(b)))
                }
                Obj.ALARM_NAME -> if (out.isNotEmpty() && t.data.isNotEmpty()) {
                    out[out.size - 1] = out.last().copy(name = String(b.readLenPrefixed()))
                }
            }
        }
        log("Alarms on watch: ${out.size}")
        return out
    }

    /**
     * Replaces the watch's whole alarm list, then switches alarms on or off overall.
     * Flags: bit 7 = enabled, bits 0-6 = repeat days. One-off alarms carry the date
     * they ring on.
     */
    fun writeAlarms(alarms: List<Alarm>, zone: ZoneId = ZoneId.systemDefault()) {
        val tlvs = ArrayList<Tlv>()
        val now = LocalDateTime.now(zone)
        for (a in alarms) {
            val flags = (a.days and 0x7F) or (if (a.enabled) 0x80 else 0)
            val data = ByteBuffer.allocate(7).put(a.hour.toByte()).put(a.minute.toByte()).put(flags.toByte())
            if (a.days == 0) {
                val time = LocalTime.of(a.hour, a.minute)
                val date = if (time.isAfter(now.toLocalTime())) now.toLocalDate() else now.toLocalDate().plusDays(1)
                data.put(date.dayOfMonth.toByte()).put(date.monthValue.toByte()).put((date.year - 2000).toByte())
            } else {
                data.put(0).put(0).put(0)
            }
            data.put(a.smartWake.toByte())
            tlvs.add(Tlv(Obj.ALARM, data.array()))
            if (a.name.isNotEmpty()) tlvs.add(Tlv(Obj.ALARM_NAME, lenPrefixed(a.name.toByteArray())))
        }
        tlvs.add(Tlv(Obj.NULL, ByteArray(0)))
        client.request(Frame(Cmd.SET_ALARMS, tlvs))
        val on = alarms.any { it.enabled }
        client.request(Frame(Cmd.SET_ALARM_ENABLED, listOf(Tlv(Obj.ALARM_STATUS, byteArrayOf(if (on) 1 else 0)))))
        log("Saved ${alarms.size} alarm(s) to the watch")
    }

    companion object {
        /** Watch day bits in Monday-first display order. */
        val WEEK = listOf("M" to 0x02, "T" to 0x04, "W" to 0x08, "T" to 0x10, "F" to 0x20, "S" to 0x40, "S" to 0x01)
    }
}
