#!/usr/bin/env python3
"""Prototype: "popular highlights" for a book from its Wikiquote page.

Two steps:

  fetch  Pull one book's section from a Wikiquote page via the MediaWiki API and
         turn its bullet list into quotes with citations.
  match  Fuzzy-locate each quote in a local EPUB and report where it sits.

The match output gives, per quote, the spine href, a [flatStart, flatEnd) range in
the same flat text that de.freal.toleo.position.TextIndex builds (non-blank body text
nodes concatenated, head/script/style skipped), and the exact book text of the match.
The app can feed that text straight into TextIndex.findQuote() to get Tolino points.

Standard library only. Python 3.10+.

    python3 highlights.py fetch --page Andy_Weir --section "The Martian" -o quotes.json
    python3 highlights.py match --epub ~/Books/the-martian.epub --quotes quotes.json -o hl.json
    python3 highlights.py run --page Andy_Weir --section "The Martian" --epub ~/Books/the-martian.epub
"""
from __future__ import annotations

import argparse
import difflib
import html
import json
import posixpath
import re
import sys
import unicodedata
import urllib.parse
import urllib.request
import zipfile
from dataclasses import asdict, dataclass, field
from html.parser import HTMLParser
from xml.etree import ElementTree

API = "https://{lang}.wikiquote.org/w/api.php"
USER_AGENT = "ToleoPopularHighlights/0.1 (personal ebook reader prototype)"


# ---------------------------------------------------------------------------
# Wikiquote


@dataclass
class Quote:
    text: str
    citation: str | None = None


def fetch_wikitext(page: str, lang: str = "en") -> str:
    params = urllib.parse.urlencode({
        "action": "parse", "page": page, "prop": "wikitext",
        "format": "json", "formatversion": "2", "redirects": "1",
    })
    req = urllib.request.Request(f"{API.format(lang=lang)}?{params}", headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=30) as r:
        data = json.load(r)
    if "error" in data:
        raise RuntimeError(f"Wikiquote API error: {data['error'].get('info', data['error'])}")
    return data["parse"]["wikitext"]


_HEADING = re.compile(r"^(={1,6})\s*(.*?)\s*\1\s*$")


def clean_markup(s: str) -> str:
    s = re.sub(r"<ref[^>]*/>", "", s)
    s = re.sub(r"<ref[^>]*>.*?</ref>", "", s, flags=re.S)
    s = re.sub(r"<!--.*?-->", "", s, flags=re.S)
    while True:  # innermost templates first, so nested ones collapse
        t = re.sub(r"\{\{[^{}]*\}\}", "", s)
        if t == s:
            break
        s = t
    s = re.sub(r"\[\[(?:[^|\]]*\|)?([^\]]*)\]\]", r"\1", s)
    s = re.sub(r"\[(?:https?:)?//\S+\s+([^\]]*)\]", r"\1", s)
    s = re.sub(r"\[(?:https?:)?//\S+\]", "", s)
    s = re.sub(r"<br\s*/?>", " ", s, flags=re.I)
    s = re.sub(r"</?[a-zA-Z][^>]*>", "", s)
    s = s.replace("'''", "").replace("''", "")
    s = html.unescape(s)
    return re.sub(r"\s+", " ", s).strip()


def parse_section(wikitext: str, section: str) -> list[Quote]:
    """Quotes from the first section whose heading contains `section` (case-insensitive).

    Wikiquote layout: `* quote`, `** citation` under it, `:` lines continue a dialogue.
    Subsections of the matched section are included.
    """
    lines = wikitext.splitlines()
    start = level = None
    for i, line in enumerate(lines):
        m = _HEADING.match(line)
        if m and section.casefold() in clean_markup(m.group(2)).casefold():
            start, level = i + 1, len(m.group(1))
            break
    if start is None:
        raise LookupError(f"no section matching {section!r}")
    quotes: list[Quote] = []
    for line in lines[start:]:
        m = _HEADING.match(line)
        if m and len(m.group(1)) <= level:
            break
        if line.startswith("**"):
            if quotes and quotes[-1].citation is None:
                quotes[-1].citation = clean_markup(line.lstrip("*")) or None
        elif line.startswith("*"):
            text = clean_markup(line[1:])
            if text:
                quotes.append(Quote(text))
        elif line.startswith(":") and quotes and quotes[-1].citation is None:
            quotes[-1].text += " " + clean_markup(line.lstrip(":"))
    return quotes


# ---------------------------------------------------------------------------
# EPUB text, mirroring TextIndex


@dataclass
class Resource:
    href: str
    text: str
    # Start offset of each text node. Nodes are concatenated without separators (as in
    # TextIndex), so "<h1>Chapter 1</h1><p>It" flattens to "Chapter 1It"; tokenising per
    # node keeps those words apart.
    breaks: list[int] = field(default_factory=list)


class _FlatText(HTMLParser):
    SKIPPED = {"head", "script", "style"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.parts: list[str] = []
        self.skip = 0

    def handle_starttag(self, tag, attrs):
        if tag in self.SKIPPED:
            self.skip += 1

    def handle_startendtag(self, tag, attrs):
        pass

    def handle_endtag(self, tag):
        if tag in self.SKIPPED and self.skip:
            self.skip -= 1

    def handle_data(self, data):
        if not self.skip and data.strip():
            self.parts.append(data)


def flat_text(xhtml: str) -> tuple[str, list[int]]:
    p = _FlatText()
    p.feed(xhtml)
    p.close()
    breaks, n = [], 0
    for part in p.parts:
        breaks.append(n)
        n += len(part)
    return "".join(p.parts), breaks


def read_epub(path: str) -> list[Resource]:
    with zipfile.ZipFile(path) as z:
        container = ElementTree.fromstring(z.read("META-INF/container.xml"))
        opf_path = next(e.get("full-path") for e in container.iter() if e.tag.endswith("rootfile"))
        opf = ElementTree.fromstring(z.read(opf_path))
        base = posixpath.dirname(opf_path)
        manifest = {e.get("id"): e.get("href") for e in opf.iter() if e.tag.endswith("}item") or e.tag == "item"}
        spine = [e.get("idref") for e in opf.iter() if e.tag.endswith("itemref") or e.tag == "itemref"]
        out = []
        for idref in spine:
            href = manifest.get(idref)
            if not href:
                continue
            full = posixpath.normpath(posixpath.join(base, urllib.parse.unquote(href)))
            try:
                raw = z.read(full).decode("utf-8", errors="replace")
            except KeyError:
                continue
            out.append(Resource(full, *flat_text(raw)))
        return out


# ---------------------------------------------------------------------------
# Matching


_WORD = re.compile(r"[\w'’]+")
_ELLIPSIS = re.compile(r"\s*(?:\[\s*(?:\.\s*){3}\]|\[…\]|(?:\.\s*){3,}|…)\s*")


def _norm(word: str) -> str:
    w = unicodedata.normalize("NFKD", word.casefold())
    return "".join(c for c in w if c.isalnum())


def tokens(text: str, breaks: list[int] | None = None) -> list[tuple[str, int, int]]:
    """(normalised word, start, end) with offsets into `text`; no word spans a break."""
    bounds = sorted(set((breaks or []) + [0])) + [len(text)]
    out = []
    for lo, hi in zip(bounds, bounds[1:]):
        for m in _WORD.finditer(text, lo, hi):
            n = _norm(m.group())
            if n:
                out.append((n, m.start(), m.end()))
    return out


@dataclass
class Match:
    href: str
    flatStart: int
    flatEnd: int
    text: str
    score: float
    bookProgression: float
    alternatives: int = 0


@dataclass
class Result:
    quote: str
    citation: str | None
    match: Match | None = None
    note: str | None = None


@dataclass
class _Doc:
    href: str
    text: str
    toks: list[tuple[str, int, int]]
    words: list[str]
    grams: dict[tuple[str, ...], list[int]] = field(default_factory=dict)
    offset: int = 0  # chars before this resource, for book progression


class Book:
    GRAM = 3

    def __init__(self, resources: list[Resource]):
        self.docs: list[_Doc] = []
        total = 0
        for r in resources:
            toks = tokens(r.text, r.breaks)
            words = [t[0] for t in toks]
            grams: dict[tuple[str, ...], list[int]] = {}
            for i in range(len(words) - self.GRAM + 1):
                grams.setdefault(tuple(words[i:i + self.GRAM]), []).append(i)
            self.docs.append(_Doc(r.href, r.text, toks, words, grams, total))
            total += len(r.text)
        self.length = max(total, 1)

    def _candidates(self, frag: list[str], limit: int = 8):
        """Likely (doc, word start) positions by voting on shared 3-grams."""
        votes: dict[tuple[int, int], int] = {}
        g = self.GRAM
        if len(frag) < g:
            for di, d in enumerate(self.docs):
                for i in range(len(d.words) - len(frag) + 1):
                    if d.words[i:i + len(frag)] == frag:
                        votes[(di, i)] = len(frag)
        else:
            for j in range(len(frag) - g + 1):
                key = tuple(frag[j:j + g])
                for di, d in enumerate(self.docs):
                    for i in d.grams.get(key, ()):
                        # Bucket nearby starts so small insertions/deletions still pile up.
                        s = max(i - j, 0)
                        votes[(di, s // 4)] = votes.get((di, s // 4), 0) + 1
        best = sorted(votes.items(), key=lambda kv: -kv[1])[:limit]
        return [(di, b * 4 if len(frag) >= g else b) for (di, b), _ in best]

    def _align(self, frag: list[str], di: int, start: int):
        d = self.docs[di]
        lo = max(start - 8, 0)
        hi = min(start + len(frag) + 12, len(d.words))
        window = d.words[lo:hi]
        sm = difflib.SequenceMatcher(None, frag, window, autojunk=False)
        blocks = [b for b in sm.get_matching_blocks() if b.size]
        if not blocks:
            return None
        a, b = lo + blocks[0].b, lo + blocks[-1].b + blocks[-1].size
        matched = sum(bl.size for bl in blocks)
        score = 2 * matched / (len(frag) + (b - a))
        return score, a, b

    def find_fragment(self, frag: list[str]):
        """All (score, doc, wordStart, wordEnd) for a fragment, best first."""
        found = {}
        for di, s in self._candidates(frag):
            r = self._align(frag, di, s)
            if r:
                score, a, b = r
                key = (di, a)
                if key not in found or found[key][0] < score:
                    found[key] = (score, di, a, b)
        return sorted(found.values(), key=lambda x: -x[0])

    def locate(self, quote: str, threshold: float = 0.8, gap: int = 400):
        frags = [tokens(f) for f in _ELLIPSIS.split(quote)]
        frags = [[t[0] for t in f] for f in frags if f]
        long = [f for f in frags if len(f) >= 3] or frags
        if not long:
            return None, "empty quote"
        weight = sum(len(f) for f in long)
        chains = []
        for score0, di, a0, b0 in self.find_fragment(long[0])[:5]:
            total, end = score0 * len(long[0]), b0
            for f in long[1:]:
                nxt = [c for c in self.find_fragment(f) if c[1] == di and end <= c[2] <= end + gap]
                if not nxt:
                    total = -1
                    break
                sc, _, _, end = nxt[0]
                total += sc * len(f)
            if total >= 0:
                chains.append((total / weight, di, a0, end))
        good = sorted((c for c in chains if c[0] >= threshold), key=lambda c: -c[0])
        if not good:
            best = max(chains, default=None, key=lambda c: c[0])
            return None, f"no match (best score {best[0]:.2f})" if best else "no match"
        score, di, a, b = good[0]
        d = self.docs[di]
        start, end = d.toks[a][1], d.toks[b - 1][2]
        # Extend over closing punctuation/quotes so the highlight looks finished.
        while end < len(d.text) and d.text[end] in ".,;:!?\"'”’)—–-":
            end += 1
        others = sum(1 for c in good[1:] if (c[1], c[2]) != (di, a) and c[0] >= score - 0.05)
        return Match(d.href, start, end, d.text[start:end], round(score, 3),
                     round((d.offset + start) / self.length, 4), others), None


def match_quotes(epub: str, quotes: list[Quote], threshold: float = 0.8) -> list[Result]:
    book = Book(read_epub(epub))
    out = []
    for q in quotes:
        m, note = book.locate(q.text, threshold)
        out.append(Result(q.text, q.citation, m, note))
    return out


# ---------------------------------------------------------------------------
# CLI


def _load_quotes(path: str) -> list[Quote]:
    with open(path, encoding="utf-8") as f:
        return [Quote(**q) for q in json.load(f)]


def _dump(obj, path: str | None):
    s = json.dumps(obj, ensure_ascii=False, indent=2)
    if path:
        with open(path, "w", encoding="utf-8") as f:
            f.write(s + "\n")
    else:
        print(s)


def _summary(results: list[Result]):
    hit = sum(1 for r in results if r.match)
    print(f"{hit}/{len(results)} quotes located", file=sys.stderr)
    for r in results:
        where = f"{r.match.href} @{r.match.flatStart} score {r.match.score}" if r.match else r.note
        print(f"  [{'x' if r.match else ' '}] {r.quote[:60]!r}: {where}", file=sys.stderr)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    def source_args(p):
        p.add_argument("--page", help="Wikiquote page title, e.g. Andy_Weir")
        p.add_argument("--section", help="heading text of the book's section, e.g. 'The Martian'")
        p.add_argument("--lang", default="en")
        p.add_argument("--wikitext", help="read wikitext from a file instead of the API")

    f = sub.add_parser("fetch", help="list a book's Wikiquote quotes")
    source_args(f)
    f.add_argument("-o", "--out")
    m = sub.add_parser("match", help="locate quotes from a JSON file in an EPUB")
    m.add_argument("--quotes", required=True)
    m.add_argument("--epub", required=True)
    m.add_argument("--threshold", type=float, default=0.8)
    m.add_argument("-o", "--out")
    r = sub.add_parser("run", help="fetch, then match")
    source_args(r)
    r.add_argument("--epub", required=True)
    r.add_argument("--threshold", type=float, default=0.8)
    r.add_argument("-o", "--out")
    a = ap.parse_args(argv)

    def get_quotes():
        if a.wikitext:
            with open(a.wikitext, encoding="utf-8") as fh:
                wt = fh.read()
        elif a.page:
            wt = fetch_wikitext(a.page, a.lang)
        else:
            ap.error("--page or --wikitext is required")
        # Whole page when no section given: a page dedicated to the book.
        return parse_section(wt, a.section) if a.section else parse_section("= _ =\n" + wt, "_")

    if a.cmd == "fetch":
        _dump([asdict(q) for q in get_quotes()], a.out)
    else:
        quotes = get_quotes() if a.cmd == "run" else _load_quotes(a.quotes)
        results = match_quotes(a.epub, quotes, a.threshold)
        _dump([asdict(x) for x in results], a.out)
        _summary(results)


if __name__ == "__main__":
    main()
