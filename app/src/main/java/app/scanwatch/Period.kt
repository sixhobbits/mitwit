package app.scanwatch

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * How much time a screen shows. Day to Year are calendar periods and also the bucket sizes
 * ("grains") the longer ranges can be charted by; the multi-year ranges end with the year
 * of the day they're opened on.
 */
enum class Range(val label: String, val years: Long = 0) {
    DAY("Day"), WEEK("Week"), MONTH("Month"), YEAR("Year"), FIVE_YEARS("5Y", 5), TEN_YEARS("10Y", 10);

    /** Bucket sizes a chart of this range can use, finest first. */
    val grains: List<Range> get() = when (this) {
        DAY -> emptyList()
        WEEK -> listOf(DAY)
        MONTH -> listOf(DAY, WEEK)
        YEAR -> listOf(DAY, WEEK, MONTH)
        FIVE_YEARS -> listOf(WEEK, MONTH, YEAR)
        TEN_YEARS -> listOf(MONTH, YEAR)
    }

    val defaultGrain: Range get() = when (this) {
        DAY, WEEK, MONTH -> DAY
        YEAR, FIVE_YEARS, TEN_YEARS -> MONTH
    }

    /** "Day" → "By day", used for the granularity picker. */
    val byLabel get() = "By ${label.lowercase()}"
}

/** A calendar period: a day, a Monday-based week, a month, a year, or 5 or 10 whole years. */
data class Period(val range: Range, val start: LocalDate) {
    val end: LocalDate = shifted(range, start, 1)

    /** Days in the period up to and including today. */
    val days: List<LocalDate>
        get() {
            val stop = minOf(end, LocalDate.now().plusDays(1))
            return generateSequence(start) { it.plusDays(1) }.takeWhile { it < stop }.toList()
        }

    fun shift(n: Long) = Period(range, shifted(range, start, n))

    val hasNext get() = end <= LocalDate.now()

    val containsToday get() = LocalDate.now().let { it >= start && it < end }

    /** The most recent day of the period that isn't in the future. */
    val latestDay: LocalDate get() = minOf(end.minusDays(1), LocalDate.now())

    /** Whether the period spans more than one calendar year. */
    val multiYear get() = range.years > 0

    /** Shorter periods are also compared with the same period a year earlier. */
    val hasYearAgo get() = range < Range.YEAR

    /** The same period one year earlier (for weeks: the week containing the same date). */
    fun yearAgo() = of(range, start.minusYears(1))

    val prevLabel get() = when (range) {
        Range.DAY -> "vs day before"; Range.WEEK -> "vs week before"; Range.MONTH -> "vs month before"
        Range.YEAR -> "vs year before"; Range.FIVE_YEARS -> "vs 5 years before"; Range.TEN_YEARS -> "vs 10 years before"
    }
    val yearAgoLabel get() = when (range) {
        Range.DAY -> "vs same day last year"; Range.WEEK -> "vs same week last year"; Range.MONTH -> "vs same month last year"
        else -> ""
    }

    /**
     * The [grain]-sized periods that make up this one, e.g. the 12 months of a year. The first
     * week can start before [start] since weeks start on Monday.
     */
    fun buckets(grain: Range): List<Period> =
        generateSequence(of(grain, start)) { it.shift(1) }.takeWhile { it.start < end }.toList()

    fun title(): String {
        val today = LocalDate.now()
        val yr = if (start.year != today.year) " ${start.year}" else ""
        return when (range) {
            Range.DAY -> when (start) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> start.format(DateTimeFormatter.ofPattern("EEE d MMM")) + yr
            }
            Range.WEEK -> {
                val last = end.minusDays(1)
                if (start.month == last.month) "${start.dayOfMonth} – ${last.format(DateTimeFormatter.ofPattern("d MMM"))}$yr"
                else "${start.format(DateTimeFormatter.ofPattern("d MMM"))} – ${last.format(DateTimeFormatter.ofPattern("d MMM"))}$yr"
            }
            Range.MONTH -> start.format(DateTimeFormatter.ofPattern("MMMM")) + yr
            Range.YEAR -> start.year.toString()
            Range.FIVE_YEARS, Range.TEN_YEARS -> "${start.year} – ${end.year - 1}"
        }
    }

    companion object {
        fun of(range: Range, day: LocalDate) = Period(range, when (range) {
            Range.DAY -> day
            Range.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            Range.MONTH -> day.withDayOfMonth(1)
            Range.YEAR -> day.withDayOfYear(1)
            Range.FIVE_YEARS, Range.TEN_YEARS -> day.withDayOfYear(1).minusYears(range.years - 1)
        })

        private fun shifted(range: Range, d: LocalDate, n: Long): LocalDate = when (range) {
            Range.DAY -> d.plusDays(n)
            Range.WEEK -> d.plusWeeks(n)
            Range.MONTH -> d.plusMonths(n)
            Range.YEAR -> d.plusYears(n)
            Range.FIVE_YEARS, Range.TEN_YEARS -> d.plusYears(n * range.years)
        }
    }
}
