# Popular highlights prototype

Stand-in for Kindle's "popular highlights": take a book's quotes from Wikiquote and locate them in the EPUB so the reader can show them as highlights. Python 3.10+, standard library only. Not wired into the app yet.

```sh
# 1. List the quotes (the novel has no page of its own; it is a section of the author's page)
python3 tools/popular_highlights/highlights.py fetch --page Andy_Weir --section "The Martian" -o martian-quotes.json

# 2. Locate them in your copy
python3 tools/popular_highlights/highlights.py match --quotes martian-quotes.json \
    --epub ~/Books/the-martian.epub -o martian-highlights.json

# or both at once
python3 tools/popular_highlights/highlights.py run --page Andy_Weir --section "The Martian" --epub ~/Books/the-martian.epub
```

Without `--section`, the whole page is read, for books that have their own Wikiquote page. `--wikitext file` parses a saved page instead of calling the API.

## How matching works

- Spine documents are flattened the way `position/TextIndex` does it: non-blank body text nodes concatenated, `head`/`script`/`style` skipped. Words are not allowed to run across node boundaries.
- Quote and book are compared as word sequences: case-folded, accents and punctuation dropped, so curly vs straight quotes, dashes and "Heaven's" vs "heaven's" don't matter.
- Candidate positions come from 3-gram votes; each is aligned with `difflib.SequenceMatcher`, scored `2·matched / (quote words + span words)`. Default threshold 0.8.
- An ellipsis in a quote splits it into fragments that must appear in order within 400 words of each other; the highlight spans the whole stretch.
- `alternatives` counts other places that scored nearly as well (repeated phrases).

Output per quote: `href`, `flatStart`/`flatEnd` into the flat text, the exact book `text`, `score` and `bookProgression`. To turn a match into Tolino positions in the app, call `TextIndex(xhtml).findQuote(match.text, …)` for that href and then `pathFor()` on both ends. `text` is copied from the book, so `findQuote`'s exact search will hit.

## Limits

- Wikiquote coverage is thin: The Martian has 8 novel quotes on the Andy Weir page (plus one from Weir's afterword essay, which won't match the novel text). The film page's lines are mostly screenplay, not book text.
- Dialogue entries with speaker labels ("Name: …") score low because the labels aren't in the prose. They are reported as no match rather than forced.
- `flatStart`/`flatEnd` follow Python's code-point indexing; `TextIndex` uses UTF-16 indices, which differ after astral characters (emoji). Re-locating by `text` avoids the problem.

Tests: `python3 -m unittest discover -s tools/popular_highlights/tests` (a small EPUB built from *Pride and Prejudice*, which is public domain).
