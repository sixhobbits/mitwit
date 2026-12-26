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

/** Commands that change the watch: clock and alarms. Call inside [WatchClient.session]. */
class WatchSettings(private val client: WatchClient, private val log: (String) -> Unit) {

    fun setTime(zone: ZoneId = ZoneId.systemDefault()) {
        client.request(Frame(Cmd.SET_TIME, listOf(timeTlv(zone))))
        log("Watch time set")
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
