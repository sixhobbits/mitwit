package app.scanwatch

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class PeriodTest {
    private val systemLocale = Locale.getDefault()

    /** Labels follow the system language; these tests expect English. */
    @Before fun useEnglish() = Locale.setDefault(Locale.US)

    @After fun restoreLocale() = Locale.setDefault(systemLocale)

    private val day = LocalDate.of(2026, 6, 17)

    @Test fun multiYearRangesEndWithTheYearOfTheDay() {
        val five = Period.of(Range.FIVE_YEARS, day)
        assertEquals(LocalDate.of(2022, 1, 1), five.start)
        assertEquals(LocalDate.of(2027, 1, 1), five.end)
        assertEquals("2022 – 2026", five.title())
        assertEquals(LocalDate.of(2017, 1, 1), five.shift(-1).start)

        val ten = Period.of(Range.TEN_YEARS, day)
        assertEquals(LocalDate.of(2017, 1, 1), ten.start)
        assertEquals(LocalDate.of(2007, 1, 1), ten.shift(-1).start)
    }

    @Test fun bucketsCoverThePeriod() {
        val year = Period.of(Range.YEAR, day)
        assertEquals(12, year.buckets(Range.MONTH).size)
        assertEquals(365, year.buckets(Range.DAY).size)
        // 2026 starts on a Thursday, so the first week starts in December 2025.
        val weeks = year.buckets(Range.WEEK)
        assertEquals(LocalDate.of(2025, 12, 29), weeks.first().start)
        assertEquals(53, weeks.size)
        assertEquals(60, Period.of(Range.FIVE_YEARS, day).buckets(Range.MONTH).size)
        assertEquals(10, Period.of(Range.TEN_YEARS, day).buckets(Range.YEAR).size)
    }

    @Test fun grainsAndDefaults() {
        assertEquals(Range.MONTH, Range.YEAR.defaultGrain)
        assertEquals(Range.MONTH, Range.TEN_YEARS.defaultGrain)
        assertTrue(Range.TEN_YEARS.defaultGrain in Range.TEN_YEARS.grains)
        assertFalse(Range.FIVE_YEARS.hasYearAgo())
        assertTrue(Range.MONTH.hasYearAgo())
    }

    private fun Range.hasYearAgo() = Period.of(this, day).hasYearAgo

    @Test fun labels() {
        val year = Period.of(Range.YEAR, day)
        assertEquals("J", bucketLabel(year, Range.MONTH, Period.of(Range.MONTH, LocalDate.of(2026, 1, 1))))
        assertEquals("F", bucketLabel(year, Range.DAY, Period.of(Range.DAY, LocalDate.of(2026, 2, 1))))
        assertEquals(null, bucketLabel(year, Range.DAY, Period.of(Range.DAY, LocalDate.of(2026, 2, 2))))
        // The week sticking out before the year gets no label.
        assertEquals(null, bucketLabel(year, Range.WEEK, year.buckets(Range.WEEK).first()))

        val five = Period.of(Range.FIVE_YEARS, day)
        assertEquals("2023", bucketLabel(five, Range.MONTH, Period.of(Range.MONTH, LocalDate.of(2023, 1, 1))))
        assertEquals(null, bucketLabel(five, Range.MONTH, Period.of(Range.MONTH, LocalDate.of(2023, 2, 1))))
        val ten = Period.of(Range.TEN_YEARS, day)
        assertEquals("'19", bucketLabel(ten, Range.MONTH, Period.of(Range.MONTH, LocalDate.of(2019, 1, 1))))
        assertEquals("Mar 2023", bucketName(five, Period.of(Range.MONTH, LocalDate.of(2023, 3, 1))))
    }

    @Test fun versionComparison() {
        assertTrue(Updater.isNewer("0.7", "0.6"))
        assertTrue(Updater.isNewer("0.10", "0.9"))
        assertTrue(Updater.isNewer("1.0", "0.9.9"))
        assertFalse(Updater.isNewer("0.5", "0.7"))
        assertFalse(Updater.isNewer("0.7", "0.7"))
        assertFalse(Updater.isNewer("0.7.0", "0.7"))
    }
}
