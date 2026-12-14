package de.freal.toleo.library

import de.freal.toleo.db.DrmStatus
import de.freal.toleo.library.IncomingFile.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingFileTest {
    @Test
    fun adobeLoanTokenIsRecognisedByTypeOrName() {
        assertEquals(Kind.AdobeToken, IncomingFile.kind("URLLink.acsm", "application/octet-stream"))
        assertEquals(Kind.AdobeToken, IncomingFile.kind(null, "application/vnd.adobe.adept+xml"))
    }

    @Test
    fun epubIsRecognisedByTypeOrName() {
        assertEquals(Kind.Epub, IncomingFile.kind("Persuasion.epub", null))
        assertEquals(Kind.Epub, IncomingFile.kind("download", "application/epub+zip; charset=binary"))
    }

    @Test
    fun otherFilesAreLeftAlone() {
        assertEquals(Kind.Other, IncomingFile.kind("guide.pdf", "application/pdf"))
        assertEquals(Kind.Other, IncomingFile.kind(null, null))
    }

    @Test
    fun onlyProtectedBooksGetAMessage() {
        assertNotNull(IncomingFile.protectedMessage(DrmStatus.ADOBE))
        assertNotNull(IncomingFile.protectedMessage(DrmStatus.LCP))
        assertNull(IncomingFile.protectedMessage(DrmStatus.NONE))
        assertNull(IncomingFile.protectedMessage(DrmStatus.UNKNOWN))
    }
}
