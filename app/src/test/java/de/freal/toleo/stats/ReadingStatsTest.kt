package de.freal.toleo.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ReadingStatsTest {
    private val zone = ZoneId.of("Australia/Melbourne")
    private val now = ZonedDateTime.of(2027, 1, 3, 12, 0, 0, 0, zone)
    private var id = 0

    private fun time(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()

    private fun session(start: Long, minutes: Int, book: String = "a", chars: Long = 0) = ReadingSession(
        id = "s${id++}", publicationId = book, title = book.uppercase(), authors = "", format = "EPUB",
        start = start, end = start + minutes * 60_000L, zone = zone.id, activeMs = minutes * 60_000L,
        charsRead = chars, charsMs = if (chars > 0) minutes * 60_000L else 0,
    )

    private fun stats(sessions: List<ReadingSession>, period: StatsPeriod, finishes: List<ActivityEvent> = emptyList()) =
        readingStats(sessions, finishes, period, now, Locale.UK)

    @Test fun readingIntoTheNewYearIsSplit() {
        val s = listOf(session(time(2026, 12, 31, 23, 30), 90))
        assertEquals(30 * 60_000L, stats(s, StatsPeriod.Year(2026)).activeMs)
        val y27 = stats(s, StatsPeriod.Year(2027))
        assertEquals(60 * 60_000L, y27.activeMs)
        assertEquals(60 * 60_000L, y27.byHour[0])
        assertEquals(60 * 60_000L, y27.overTime.first().activeMs)
        assertEquals(12, y27.overTime.size)
        assertEquals(1, y27.sessions)
    }

    @Test fun speedComesFromMeasuredTextOnly() {
        // 22 characters a second is the reader's 250 words a minute.
        val s = listOf(session(time(2027, 1, 2, 9), 10, chars = 22L * 600), session(time(2027, 1, 2, 20), 60, book = "pdf"))
        val r = stats(s, StatsPeriod.Last30Days)
        assertEquals(250, r.wpm)
        assertEquals(2500, r.words)
        assertEquals(listOf("pdf", "a"), r.books.map { it.publicationId })
        assertNull(r.books.first().wpm)
    }

    @Test fun streaks() {
        val s = listOf(1, 2, 3, 4, 10).map { session(time(2026, 12, it, 9), 5) } + session(time(2027, 1, 1, 9), 5) + session(time(2027, 1, 2, 9), 5)
        val r = stats(s, StatsPeriod.AllTime)
        assertEquals(4, r.longestStreak)
        assertEquals(2, r.currentStreak) // today has no reading yet
        assertEquals(7, r.daysRead)
    }

    @Test fun quickLooksAreLeftOut() {
        val look = session(time(2027, 1, 2, 9), 1).copy(activeMs = 5_000)
        assertEquals(0, stats(listOf(look), StatsPeriod.AllTime).sessions)
    }

    @Test fun finishedBooksFollowTheLastMark() {
        fun mark(type: EventType, book: String, t: Long) = newEvent(type, t, book)
        val marks = listOf(
            mark(EventType.FINISHED, "a", time(2026, 6, 1, 9)),
            mark(EventType.FINISHED, "b", time(2026, 6, 2, 9)),
            mark(EventType.UNFINISHED, "b", time(2026, 6, 3, 9)),
            mark(EventType.FINISHED, "c", time(2027, 1, 1, 9)),
        )
        assertEquals(1, stats(emptyList(), StatsPeriod.Year(2026), marks).booksFinished)
        assertEquals(2, stats(emptyList(), StatsPeriod.AllTime, marks).booksFinished)
    }

    @Test fun periods() {
        val s = listOf(session(time(2024, 5, 1, 9), 5), session(time(2027, 1, 2, 9), 5))
        assertEquals(listOf(2027, 2024), yearsWithReading(s, now))
        assertEquals(30, stats(s, StatsPeriod.Last30Days).overTime.size)
        assertEquals(1, stats(s, StatsPeriod.Last30Days).sessions)
        assertEquals(listOf("2024", "2025", "2026", "2027"), stats(s, StatsPeriod.AllTime).overTime.map { it.label })
    }

    @Test fun describesEvents() {
        assertEquals("Finished “Emma”", newEvent(EventType.FINISHED, 0, "x").describe("Emma"))
        assertEquals("Finished “Emma”", newEvent(EventType.FINISHED, 0, "x", detail = detailJson("title" to "Emma")).describe(null))
        assertEquals("FROM_THE_FUTURE", newEvent(EventType.PAGE, 0, null).copy(type = "FROM_THE_FUTURE").describe(null))
        assertEquals("1 h 5 min", formatDuration(65 * 60_000L))
    }
}
