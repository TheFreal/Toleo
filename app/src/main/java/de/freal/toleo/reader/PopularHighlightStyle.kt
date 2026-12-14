package de.freal.toleo.reader

import android.os.Parcel
import android.os.Parcelable
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.html.HtmlDecorationTemplate
import org.readium.r2.navigator.html.HtmlDecorationTemplates

/**
 * Popular highlights (Wikiquote quotes) are drawn as a dotted underline, so they never look like
 * the reader's own filled highlights, and both can sit on the same text.
 */
data class PopularHighlightStyle(val tint: Int) : Decoration.Style {
    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = dest.writeInt(tint)

    companion object {
        @JvmField val CREATOR = object : Parcelable.Creator<PopularHighlightStyle> {
            override fun createFromParcel(source: Parcel) = PopularHighlightStyle(source.readInt())
            override fun newArray(size: Int) = arrayOfNulls<PopularHighlightStyle>(size)
        }

        /** Slate blue, away from the yellow/green/blue/pink highlight colours; lighter on dark pages. */
        fun forTheme(dark: Boolean) = PopularHighlightStyle(if (dark) 0xFF8FA6C4.toInt() else 0xFF5C6F8A.toInt())

        private fun css(c: Int) = "rgb(${(c shr 16) and 0xff}, ${(c shr 8) and 0xff}, ${c and 0xff})"

        private val template = HtmlDecorationTemplate(
            layout = HtmlDecorationTemplate.Layout.BOXES,
            width = HtmlDecorationTemplate.Width.WRAP,
            element = { d ->
                val tint = (d.style as? PopularHighlightStyle)?.tint ?: 0xFF5C6F8A.toInt()
                """<div class="toleo-popular" style="--toleo-popular: ${css(tint)};"/>"""
            },
            stylesheet = """
                .toleo-popular {
                    box-sizing: border-box;
                    border: 0 dotted var(--toleo-popular);
                    border-bottom-width: 2px;
                }
            """.trimIndent(),
        )

        /** Readium's own highlight and underline templates plus this one. */
        fun templates(): HtmlDecorationTemplates =
            HtmlDecorationTemplates.defaultTemplates().copy().apply { set(PopularHighlightStyle::class, template) }
    }
}
