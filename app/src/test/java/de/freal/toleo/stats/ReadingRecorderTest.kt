package de.freal.toleo.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadingRecorderTest {
    private var clock = 0L
    private val sessions = LinkedHashMap<String, ReadingSession>()
    private val events = mutableListOf<ActivityEvent>()
    private val sink = object : ActivitySink {
        override fun save(session: ReadingSession) { sessions[session.id] = session }
        override fun add(event: ActivityEvent) { events += event }
    }
    private val recorder = ReadingRecorder("b", "Book", "Author", "EPUB", sink, now = { T0 + clock }, elapsed = { clock })

    private val session get() = sessions.values.last()
    private fun pass(seconds: Int) { clock += seconds * 1000L }
    private fun page(n: Int, resource: Int = 0) = Place(resource, n / 10.0, chars = 10_000, total = n / 100.0)
    private fun pages() = events.filter { it.type == EventType.PAGE.name }

    @Test fun measuresTimeAndSpeedOfForwardReading() {
        recorder.resume()
        recorder.show(page(0)); pass(50)
        recorder.show(page(1)); pass(50)
        recorder.show(page(2)); pass(10)
        recorder.stop(ends = true)
        assertEquals(1, sessions.size)
        assertEquals(110_000, session.activeMs)
        assertEquals(2_000, session.charsRead)
        assertEquals(100_000, session.charsMs)
        assertEquals(2, session.pageTurns)
        assertEquals(0.0, session.startProgress!!, 0.0)
        assertEquals(0.02, session.endProgress!!, 0.0)
        assertEquals(T0 + 110_000, session.end)
        assertEquals(110_000L, pages().sumOf { it.durationMs!! })
    }

    @Test fun lastPageOfAChapterCounts() {
        recorder.resume()
        recorder.show(page(9)); pass(40)
        recorder.show(page(0, resource = 1))
        assertEquals(1_000.0, session.charsRead.toDouble(), 1.0)
    }

    @Test fun jumpsFlickingAndTurningBackDontCountAsText() {
        recorder.resume()
        recorder.show(page(0)); pass(50)
        recorder.jump()
        recorder.show(page(5)); pass(1) // 1,000 characters in a second
        recorder.show(page(6)); pass(50)
        recorder.show(page(5))
        assertEquals(0, session.charsRead)
        assertEquals(0, session.pageTurns)
        assertEquals(101_000, session.activeMs)
    }

    @Test fun aPageLeftOpenCountsOnlyUpToTheCap() {
        recorder.resume()
        recorder.show(page(0)); pass(3600)
        recorder.show(page(1))
        assertEquals(ReadingRecorder.IDLE_CAP_MS, session.activeMs)
        assertEquals(0, session.charsRead)
        assertEquals(1, session.pageTurns)
    }

    @Test fun rotationKeepsTheSession() {
        recorder.resume()
        recorder.show(page(0)); pass(20)
        recorder.stop(ends = false); pass(5); recorder.resume(); pass(20)
        recorder.show(page(1))
        assertEquals(1, sessions.size)
        assertEquals(40_000, session.activeMs)
        assertEquals(40_000, session.charsMs)
    }

    @Test fun leavingStartsANewSessionButThePageKeepsItsTime() {
        recorder.resume()
        recorder.show(page(0)); pass(30)
        recorder.stop(ends = true); pass(600); recorder.resume(); pass(20)
        recorder.show(page(1))
        assertEquals(2, sessions.size)
        assertEquals(listOf(30_000L, 20_000L), sessions.values.map { it.activeMs })
        assertEquals(50_000, session.charsMs)
        assertEquals(listOf(30_000L, 20_000L), pages().map { it.durationMs })
    }

    @Test fun pdfPagesCountWithoutText() {
        recorder.resume()
        recorder.show(Place(0, 0.0, 0, 0.0)); pass(30)
        recorder.show(Place(0, 0.1, 0, 0.1)); pass(1)
        recorder.show(Place(0, 0.2, 0, 0.2))
        assertEquals(1, session.pageTurns)
        assertNull(session.wpm())
    }

    private companion object {
        const val T0 = 1_800_000_000_000L
    }
}
