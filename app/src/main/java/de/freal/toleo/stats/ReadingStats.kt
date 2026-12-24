package de.freal.toleo.stats

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

/** The time span the statistics cover. */
sealed interface StatsPeriod {
    data object Last30Days : StatsPeriod
    data class Year(val year: Int) : StatsPeriod
    data object AllTime : StatsPeriod
}

/** One bar of the charts over time. [wpm] is null when no speed was measured. */
data class StatsBucket(val label: String, val name: String, val activeMs: Long, val wpm: Int?)

data class BookStats(
    val publicationId: String,
    val title: String,
    val authors: String,
    val activeMs: Long,
    val wpm: Int?,
    val sessions: Int,
    val lastRead: Long,
    val progress: Double?,
    val finished: Boolean,
)

data class ReadingStats(
    val activeMs: Long,
    val words: Long,
    val wpm: Int?,
    val sessions: Int,
    val pageTurns: Int,
    val daysRead: Int,
    val longestSessionMs: Long,
    val longestStreak: Int,
    /** Days in a row up to today (or yesterday, while today has no reading yet), whatever the period. */
    val currentStreak: Int,
    val booksFinished: Int,
    /** Books read in the period, most time first. */
    val books: List<BookStats>,
    val overTime: List<StatsBucket>,
    /** Reading time by hour of the day, 0 to 23. */
    val byHour: List<Long>,
    /** Reading time by weekday, Monday first. */
    val byWeekday: List<Long>,
)

/** A part of a session within one hour of one day. */
private class Slice(val session: ReadingSession, val date: LocalDate, val hour: Int, val share: Double) {
    val activeMs = session.activeMs * share
}

/** Characters per word, spaces included, matching the reader's starting speed (22 characters a second is 250 words a minute). */
private const val CHARS_PER_WORD = 22.0 * 60 / 250

/** Shorter sessions are a quick look at a book; they stay in the log but out of the statistics. */
const val MIN_SESSION_MS = 10_000L

/** A day counts for "days read" and streaks from this much reading. */
private const val MIN_DAY_MS = 60_000.0

fun wordsIn(chars: Long): Long = (chars / CHARS_PER_WORD).toLong()

/** Words per minute, or null when too little text was measured to tell. */
fun wordsPerMinute(chars: Long, ms: Long): Int? =
    if (ms < 30_000 || chars <= 0) null else (chars / CHARS_PER_WORD / (ms / 60_000.0)).roundToInt()

fun ReadingSession.wpm(): Int? = wordsPerMinute(charsRead, charsMs)

fun ReadingSession.zoneId(): ZoneId = runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.systemDefault())

/** Years with any reading, newest first; always includes the current one. */
fun yearsWithReading(sessions: List<ReadingSession>, now: ZonedDateTime): List<Int> =
    (sessions.map { Instant.ofEpochMilli(it.start).atZone(it.zoneId()).year } + now.year).distinct().sortedDescending()

/**
 * Statistics over [period]. Sessions are split at each full hour, so reading into the night counts for
 * both days (and both years). [finishEvents] are the FINISHED and UNFINISHED log entries, oldest first.
 */
fun readingStats(
    sessions: List<ReadingSession>,
    finishEvents: List<ActivityEvent>,
    period: StatsPeriod,
    now: ZonedDateTime,
    locale: Locale = Locale.getDefault(),
): ReadingStats {
    val today = now.toLocalDate()
    fun covers(day: LocalDate) = when (period) {
        StatsPeriod.Last30Days -> day > today.minusDays(30) && day <= today
        is StatsPeriod.Year -> day.year == period.year
        StatsPeriod.AllTime -> true
    }

    val allSlices = sessions.filter { it.activeMs >= MIN_SESSION_MS }.flatMap(::slices)
    val slices = allSlices.filter { covers(it.date) }

    val finishedAt = finishEvents.filter { it.publicationId != null }.groupBy { it.publicationId!! }
        .mapNotNull { (id, events) -> events.last().takeIf { it.type == EventType.FINISHED.name }?.let { id to it.time } }
        .toMap().filterValues { covers(Instant.ofEpochMilli(it).atZone(now.zone).toLocalDate()) }

    val books = slices.groupBy { it.session.publicationId }.map { (id, parts) ->
        val read = parts.map { it.session }.distinct()
        val latest = read.maxBy { it.start }
        BookStats(
            publicationId = id,
            title = latest.title,
            authors = latest.authors,
            activeMs = parts.sumOf { it.activeMs }.toLong(),
            wpm = speed(parts),
            sessions = read.size,
            lastRead = latest.end,
            progress = latest.endProgress,
            finished = id in finishedAt,
        )
    }.sortedByDescending { it.activeMs }

    val days = readingDays(slices)
    return ReadingStats(
        activeMs = slices.sumOf { it.activeMs }.toLong(),
        words = wordsIn(slices.sumOf { it.session.charsRead * it.share }.toLong()),
        wpm = speed(slices),
        sessions = slices.map { it.session.id }.distinct().size,
        pageTurns = slices.sumOf { it.session.pageTurns * it.share }.roundToInt(),
        daysRead = days.size,
        longestSessionMs = slices.maxOfOrNull { it.session.activeMs } ?: 0,
        longestStreak = longestStreak(days),
        currentStreak = currentStreak(readingDays(allSlices), today),
        booksFinished = finishedAt.size,
        books = books,
        overTime = buckets(slices, period, today, locale),
        byHour = (0..23).map { h -> slices.filter { it.hour == h }.sumOf { it.activeMs }.toLong() },
        byWeekday = (1..7).map { d -> slices.filter { it.date.dayOfWeek.value == d }.sumOf { it.activeMs }.toLong() },
    )
}

private fun speed(slices: List<Slice>): Int? =
    wordsPerMinute(slices.sumOf { it.session.charsRead * it.share }.toLong(), slices.sumOf { it.session.charsMs * it.share }.toLong())

private fun slices(s: ReadingSession): List<Slice> {
    val zone = s.zoneId()
    var from = Instant.ofEpochMilli(s.start).atZone(zone)
    val end = Instant.ofEpochMilli(s.end).atZone(zone)
    val length = (s.end - s.start).toDouble()
    if (length <= 0) return listOf(Slice(s, from.toLocalDate(), from.hour, 1.0))
    return buildList {
        while (from < end) {
            val to = minOf(from.truncatedTo(ChronoUnit.HOURS).plusHours(1), end)
            add(Slice(s, from.toLocalDate(), from.hour, ChronoUnit.MILLIS.between(from, to) / length))
            from = to
        }
    }
}

private fun readingDays(slices: List<Slice>): Set<LocalDate> =
    slices.groupBy { it.date }.filterValues { parts -> parts.sumOf { it.activeMs } >= MIN_DAY_MS }.keys

private fun longestStreak(days: Set<LocalDate>): Int =
    days.filter { it.minusDays(1) !in days }.maxOfOrNull { first -> generateSequence(first) { it.plusDays(1) }.takeWhile { it in days }.count() } ?: 0

private fun currentStreak(days: Set<LocalDate>, today: LocalDate): Int =
    generateSequence(if (today in days) today else today.minusDays(1)) { it.minusDays(1) }.takeWhile { it in days }.count()

/** Bars per day, month or year, whichever suits the period; spans without reading get an empty bar. */
private fun buckets(slices: List<Slice>, period: StatsPeriod, today: LocalDate, locale: Locale): List<StatsBucket> {
    fun bucket(label: String, name: String, parts: List<Slice>?) =
        StatsBucket(label, name, parts.orEmpty().sumOf { it.activeMs }.toLong(), speed(parts.orEmpty()))

    fun months(from: YearMonth, to: YearMonth): List<StatsBucket> {
        val byMonth = slices.groupBy { YearMonth.from(it.date) }
        return generateSequence(from) { it.plusMonths(1) }.takeWhile { it <= to }.map { m ->
            bucket(m.month.getDisplayName(TextStyle.SHORT, locale), "${m.month.getDisplayName(TextStyle.FULL, locale)} ${m.year}", byMonth[m])
        }.toList()
    }

    return when (period) {
        StatsPeriod.Last30Days -> {
            val byDay = slices.groupBy { it.date }
            (29 downTo 0).map { today.minusDays(it.toLong()) }.map { d ->
                val month = d.month.getDisplayName(TextStyle.SHORT, locale)
                bucket("${d.dayOfMonth} $month", "${d.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)} ${d.dayOfMonth} $month", byDay[d])
            }
        }
        is StatsPeriod.Year -> months(YearMonth.of(period.year, 1), YearMonth.of(period.year, 12))
        StatsPeriod.AllTime -> {
            val first = slices.minOfOrNull { it.date } ?: today
            if (ChronoUnit.MONTHS.between(YearMonth.from(first), YearMonth.from(today)) < 24) {
                months(YearMonth.from(first), YearMonth.from(today))
            } else {
                val byYear = slices.groupBy { it.date.year }
                (first.year..today.year).map { bucket("$it", "$it", byYear[it]) }
            }
        }
    }
}
