package de.freal.toleo.stats

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs

/** Where the reader is in a book. */
data class Place(
    /** Index of the chapter file in reading order; 0 for a PDF, which has only one. */
    val resource: Int,
    /** Start of the screen within the resource, 0..1. */
    val progression: Double,
    /** Length of the resource's text; 0 if unknown (PDFs). */
    val chars: Int,
    /** Progress through the whole book, 0..1. */
    val total: Double?,
)

/**
 * Measures reading in one opened book: how long, how far, and how fast. A reader reports each screen
 * it shows with [show]; [resume] and [stop] follow the reader coming to the foreground and leaving it.
 *
 * Time on a page counts up to [IDLE_CAP_MS], as the reader keeps the display on and a phone may just lie
 * there. Speed comes only from plain forward reading: jumps, turning back, flicking through and pages
 * left open are timed but say nothing about speed.
 *
 * Kept in the reader's ViewModel, so a rotation doesn't end the session. Main thread only.
 */
class ReadingRecorder(
    private val publicationId: String,
    private val title: String,
    private val authors: String,
    private val format: String,
    private val sink: ActivitySink = ActivityLog,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    /** Details for the start of a session, such as the text size it was read at (a JSON object). */
    private val settings: () -> String? = { null },
) {
    private var session: ReadingSession? = null
    private var place: Place? = null
    private var jumped = false

    /** [elapsed] when the running stretch on this page began; null while paused. */
    private var since: Long? = null

    /** Time on the current page, and how much of it went into a session and into the log already. */
    private var pageMs = 0L
    private var creditedMs = 0L
    private var loggedMs = 0L

    fun resume() {
        if (since != null) return
        since = elapsed()
        if (session != null) return // back from a rotation
        val start = now()
        val s = ReadingSession(
            id = UUID.randomUUID().toString(),
            publicationId = publicationId, title = title, authors = authors, format = format,
            start = start, end = start, zone = ZoneId.systemDefault().id,
            startProgress = place?.total, endProgress = place?.total,
        )
        session = s
        sink.save(s)
        sink.add(newEvent(EventType.READING_STARTED, start, publicationId, s.id, progress = place?.total, detail = settings()))
    }

    /** The reader left the foreground. Unless it is only being recreated, that [ends] the session. */
    fun stop(ends: Boolean) {
        if (since == null && !ends) return
        countTime()
        since = null
        if (ends) logPage(chars = null)
        save()
        val done = session ?: return
        if (!ends) return
        sink.add(
            newEvent(
                EventType.READING_ENDED, done.end, publicationId, done.id, done.activeMs, done.charsRead, done.endProgress,
                detailJson("pageTurns" to done.pageTurns),
            ),
        )
        session = null
    }

    /** The next [show] is the target of a jump (contents, search, slider), not a page read up to. */
    fun jump() { jumped = true }

    /** The screen now shows [next]. Reporting the same screen again only refreshes what is known about it. */
    fun show(next: Place) {
        val previous = place
        if (previous != null && previous.resource == next.resource && abs(previous.progression - next.progression) < SAME_PLACE) {
            place = next
            return
        }
        if (previous != null) leave(previous, next)
        place = next
        pageMs = 0; creditedMs = 0; loggedMs = 0
        if (since != null) since = elapsed()
        session = session?.let { it.copy(startProgress = it.startProgress ?: next.total, endProgress = next.total ?: it.endProgress) }
        save()
    }

    private fun leave(from: Place, to: Place) {
        countTime()
        val forward = !jumped && (to.resource > from.resource || (to.resource == from.resource && to.progression > from.progression))
        jumped = false
        val chars = if (forward) charsBetween(from, to) else 0
        val seconds = pageMs / 1000.0
        val read = chars > 0 && pageMs <= IDLE_CAP_MS && chars / seconds <= MAX_CPS
        // Without a text length (PDFs), a page counts as read once it was up for a moment.
        val turned = if (chars > 0) read || pageMs > IDLE_CAP_MS else forward && pageMs >= MIN_PAGE_MS
        session = session?.let {
            it.copy(
                charsRead = it.charsRead + if (read) chars else 0,
                charsMs = it.charsMs + if (read) pageMs else 0,
                pageTurns = it.pageTurns + if (turned) 1 else 0,
            )
        }
        logPage(chars.takeIf { read })
    }

    private fun charsBetween(from: Place, to: Place): Long = when (to.resource) {
        from.resource -> (to.progression - from.progression) * from.chars
        from.resource + 1 -> (1 - from.progression) * from.chars
        else -> 0.0
    }.toLong().coerceAtLeast(0)

    /** Adds the time since the last call to the page and, up to the cap, to the session. */
    private fun countTime() {
        val t = elapsed()
        since?.let { pageMs += t - it; since = t }
        val credit = pageMs.coerceAtMost(IDLE_CAP_MS)
        session = session?.let { it.copy(activeMs = it.activeMs + credit - creditedMs) }
        creditedMs = credit
    }

    /** Logs the time on the current page that isn't in the log yet, so entries can be added up. */
    private fun logPage(chars: Long?) {
        val p = place ?: return
        if (pageMs <= loggedMs) return
        sink.add(
            newEvent(
                EventType.PAGE, now(), publicationId, session?.id, pageMs - loggedMs, chars, p.total,
                detailJson("resource" to p.resource, "progression" to p.progression),
            ),
        )
        loggedMs = pageMs
    }

    private fun save() {
        session = session?.let { it.copy(end = now().coerceAtLeast(it.start)) }?.also(sink::save)
    }

    companion object {
        /** A page open for longer than this was left lying there; the rest isn't reading time. */
        const val IDLE_CAP_MS = 5 * 60 * 1000L

        /** Faster than this (about 900 words a minute) is flicking through. */
        const val MAX_CPS = 80.0

        private const val MIN_PAGE_MS = 2_000L
        private const val SAME_PLACE = 1e-4
    }
}

/** Runs [recorder] while this reader is in the foreground. */
fun ComponentActivity.trackReading(recorder: ReadingRecorder) {
    lifecycle.addObserver(
        LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> recorder.resume()
                Lifecycle.Event.ON_STOP -> recorder.stop(ends = !isChangingConfigurations)
                else -> Unit
            }
        },
    )
}
