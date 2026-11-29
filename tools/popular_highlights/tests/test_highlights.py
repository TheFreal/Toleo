"""Tests on a small EPUB built from public-domain text (Pride and Prejudice, ch. 1-2).

Run: python3 -m unittest discover -s tools/popular_highlights/tests
"""
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import highlights as hl  # noqa: E402

CH1 = """<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 1</title><style>p { margin: 0 }</style></head>
<body>
  <h1>Chapter 1</h1>
  <p>It is a truth universally acknowledged, that a single man in possession of a good fortune,
  must be in want of a wife.</p>
  <p>However little known the feelings or views of such a man may be on his first entering a
  neighbourhood, this truth is so well fixed in the minds of the surrounding families, that he is
  considered the rightful property of some one or other of their daughters.</p>
  <p>&#8220;My dear Mr. Bennet,&#8221; said his lady to him one day, &#8220;have you heard that
  Netherfield Park is let at last?&#8221;</p>
  <p>Mr. Bennet replied that he had not.</p>
  <p>&#8220;You mistake me, my dear. I have a high respect for your nerves. They are my old
  friends. I have heard you mention them with consideration these <em>last twenty years</em>
  at least.&#8221;</p>
</body>
</html>"""

CH2 = """<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 2</title></head>
<body>
  <h1>Chapter 2</h1>
  <p>Mr. Bennet was among the earliest of those who waited on Mr. Bingley. He had always intended
  to visit him, though to the last always assuring his wife that he should not go.</p>
  <p>&#8220;Don&#8217;t keep coughing so, Kitty, for heaven&#8217;s sake! Have a little
  compassion on my nerves. You tear them to pieces.&#8221;</p>
</body>
</html>"""

OPF = """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Test</dc:title></metadata>
  <manifest>
    <item id="c1" href="text/chapter%201.xhtml" media-type="application/xhtml+xml"/>
    <item id="c2" href="text/chapter2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="c1"/><itemref idref="c2"/></spine>
</package>"""

CONTAINER = """<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>"""

# Shaped like a Wikiquote author page; the quotes are deliberately a bit off from the book text.
WIKITEXT = """'''Jane Austen''' was an English novelist.
== Quotes ==
* Unrelated quote.
== ''[[Pride and Prejudice]]'' (1813) ==
''All page numbers from a hypothetical edition''
* It is a truth universally acknowledged, that a single man in possession of a good fortune must be in want of a wife.
** Chapter 1 (p. 1)
* "I have a high respect for your nerves. They are my old friends. I have heard you mention them with consideration these last twenty years at least."
** Chapter 1
* "Don't keep coughing so, Kitty, for Heaven's sake! ... You tear them to pieces."
** Chapter 2
* However little known the feelings of such a man may be on his first entering a neighborhood, this truth is so well fixed in the minds of the surrounding families.
** Chapter 1<ref>{{cite book|title=x}}</ref>
* Elizabeth: The more I see of the world, the more am I dissatisfied with it.
** Chapter 24
=== Dialogue ===
* '''Mrs. Bennet''': Have you heard that Netherfield Park is let at last?
: '''Mr. Bennet''': No.
== Emma (1815) ==
* Not in this book.
"""


class HighlightsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.epub = os.path.join(cls.tmp.name, "test.epub")
        with zipfile.ZipFile(cls.epub, "w") as z:
            z.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
            z.writestr("META-INF/container.xml", CONTAINER)
            z.writestr("OEBPS/content.opf", OPF)
            z.writestr("OEBPS/text/chapter 1.xhtml", CH1)
            z.writestr("OEBPS/text/chapter2.xhtml", CH2)
        cls.quotes = hl.parse_section(WIKITEXT, "Pride and Prejudice")
        cls.results = hl.match_quotes(cls.epub, cls.quotes)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_section_parsing(self):
        texts = [q.text for q in self.quotes]
        self.assertEqual(len(texts), 6)
        self.assertNotIn("Unrelated quote.", texts)
        self.assertNotIn("Not in this book.", texts)
        self.assertEqual(self.quotes[0].citation, "Chapter 1 (p. 1)")
        self.assertEqual(self.quotes[3].citation, "Chapter 1")  # <ref> stripped
        self.assertEqual(texts[5], "Mrs. Bennet: Have you heard that Netherfield Park is let at last? Mr. Bennet: No.")

    def test_flat_text_skips_head_and_blank_nodes(self):
        res = hl.read_epub(self.epub)
        self.assertEqual([r.href for r in res], ["OEBPS/text/chapter 1.xhtml", "OEBPS/text/chapter2.xhtml"])
        self.assertTrue(res[0].text.startswith("Chapter 1It is a truth"))
        self.assertNotIn("margin", res[0].text)

    def test_near_exact_quote_with_punctuation_difference(self):
        m = self.results[0].match
        self.assertIsNotNone(m)
        self.assertEqual(m.href, "OEBPS/text/chapter 1.xhtml")
        self.assertTrue(m.text.startswith("It is a truth universally"))
        self.assertTrue(m.text.endswith("in want of a wife."))
        self.assertGreater(m.score, 0.99)

    def test_quote_across_inline_markup_and_curly_quotes(self):
        m = self.results[1].match
        self.assertIsNotNone(m)
        self.assertTrue(m.text.startswith("I have a high respect"))
        self.assertTrue(m.text.endswith("at least.”"))

    def test_ellipsis_spans_the_gap(self):
        m = self.results[2].match
        self.assertIsNotNone(m)
        self.assertEqual(m.href, "OEBPS/text/chapter2.xhtml")
        self.assertIn("compassion on my nerves", m.text)
        self.assertTrue(m.text.endswith("pieces.”"))

    def test_fuzzy_dropped_words_and_spelling(self):
        m = self.results[3].match
        self.assertIsNotNone(m)
        self.assertTrue(m.text.startswith("However little known"))
        self.assertTrue(m.text.endswith("surrounding families,"))
        self.assertLess(m.score, 1.0)
        self.assertGreaterEqual(m.score, 0.8)

    def test_absent_quote_is_not_matched(self):
        self.assertIsNone(self.results[4].match)
        self.assertTrue(self.results[4].note.startswith("no match"))

    def test_speaker_labels_drag_score_down(self):
        # Dialogue entries carry speaker names that aren't in the prose; reported, not forced.
        r = self.results[5]
        if r.match:
            self.assertIn("Netherfield Park is let at last", r.match.text)

    def test_offsets_slice_back_to_text(self):
        res = {r.href: r.text for r in hl.read_epub(self.epub)}
        for r in self.results:
            if r.match:
                self.assertEqual(res[r.match.href][r.match.flatStart:r.match.flatEnd], r.match.text)


if __name__ == "__main__":
    unittest.main()
