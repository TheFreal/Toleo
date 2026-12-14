package de.freal.toleo.library

import de.freal.toleo.db.DrmStatus

/**
 * Files handed to Toleo from elsewhere ("Open with" / "Share"), most often a library loan that
 * Libby offered as a download. DRM-free EPUBs open in Toleo's reader. An Adobe loan arrives
 * either as an .acsm fulfilment token or as an EPUB that Adobe software has already fulfilled,
 * and Toleo can't open either.
 */
object IncomingFile {
    enum class Kind { Epub, AdobeToken, Other }

    const val ADOBE_TOKEN_MIME = "application/vnd.adobe.adept+xml"

    fun kind(fileName: String?, mimeType: String?): Kind {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val name = fileName?.lowercase().orEmpty()
        return when {
            mime == ADOBE_TOKEN_MIME || name.endsWith(".acsm") -> Kind.AdobeToken
            mime == "application/epub+zip" || name.endsWith(".epub") -> Kind.Epub
            else -> Kind.Other
        }
    }

    const val ADOBE_TOKEN_MESSAGE =
        "This is an Adobe-protected loan (.acsm). Toleo can only open DRM-free EPUBs, so read this one in Libby."

    /** Why a protected file can't be read, or null if it can. */
    fun protectedMessage(drm: DrmStatus?): String? = when (drm) {
        DrmStatus.ADOBE -> "This EPUB is Adobe-protected. Toleo can only open DRM-free EPUBs, so read this one in Libby."
        DrmStatus.LCP -> "This EPUB is LCP-protected. Toleo can't open it yet."
        else -> null
    }
}
