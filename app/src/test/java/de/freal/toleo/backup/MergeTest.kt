package de.freal.toleo.backup

import de.freal.toleo.db.AnnotationEntity
import de.freal.toleo.db.AnnotationType
import de.freal.toleo.db.PositionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeTest {
    private fun position(modified: Long, server: String? = null, at: String? = "p$modified", locator: String? = "l$modified") =
        PositionEntity("b", serverId = server, tolinoPosition = at, locatorJson = locator, modified = modified)

    private fun highlight(id: String, modified: Long = 1, server: String? = null, dirty: Boolean = false, color: Int = 1, deleted: Boolean = false) =
        AnnotationEntity(id, "b", AnnotationType.HIGHLIGHT, serverId = server, transientId = "t$id", modified = modified, dirty = dirty, color = color, deleted = deleted)

    @Test fun newerPositionHereStays() {
        assertNull(mergePosition(position(1), position(2), synced = true, localOnly = false))
    }

    @Test fun newerPositionFromTheBackupIsSentToTheCloudRow() {
        val merged = mergePosition(position(3, server = "old"), position(2, server = "now"), synced = true, localOnly = false)!!
        assertEquals("now", merged.serverId)
        assertEquals("p3", merged.tolinoPosition)
        assertTrue(merged.dirty)
    }

    @Test fun localBooksPositionsAreNeverSent() {
        assertFalse(mergePosition(position(3), position(2), synced = false, localOnly = true)!!.dirty)
    }

    @Test fun preciseSpotIsFilledIn() {
        val merged = mergePosition(position(2), position(2, server = "s", locator = null), synced = true, localOnly = false)!!
        assertEquals("l2", merged.locatorJson)
        assertEquals("s", merged.serverId)
    }

    @Test fun highlightsDeletedInTheCloudStayDeleted() {
        assertNull(mergeAnnotation(highlight("a", server = "s"), null, synced = true))
        assertEquals("a", mergeAnnotation(highlight("a", server = "s"), null, synced = false)?.id)
    }

    @Test fun highlightsThatNeverReachedTheCloudComeBack() {
        assertTrue(mergeAnnotation(highlight("a", dirty = true), null, synced = true)!!.dirty)
        assertNull(mergeAnnotation(highlight("a", dirty = true, deleted = true), null, synced = true))
    }

    @Test fun colourReturnsToAFetchedHighlight() {
        val merged = mergeAnnotation(highlight("a", server = "s", color = 7), highlight("fetched", server = "s"), synced = true)!!
        assertEquals("fetched", merged.id)
        assertEquals(7, merged.color)
        assertNull(mergeAnnotation(highlight("a", color = 7), highlight("a"), synced = true)) // recoloured here since
    }
}
