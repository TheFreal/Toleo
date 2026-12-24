# Toleo

An Android reader for your tolino cloud library, built for the Pixel 10 Pro Fold: open-book two-page view when unfolded, page-flip animations, warm/sepia/dark/AMOLED-black modes, justified text, highlights and notes that sync with tolino.

Package: `de.freal.toleo` · Kotlin, Jetpack Compose, Readium 3.4, Room, WorkManager, OkHttp.

## Build and install

Requirements: Android SDK with platform 37, JDK 17+ (Android Studio's bundled JBR works).

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio and run the `app` configuration.

## Using it

1. Pick your bookseller and sign in on its own page (a WebView; Toleo never sees the password).
2. The phone registers as a tolino device (an account allows five; manage them under Account & devices).
3. Tap a book to download and open it. Long-press a book for download/remove, finished, or delete (uploads).
4. In the reader: tap the left/right edge or use the volume keys to turn pages; tap the centre for the toolbar; long-press text for **Highlight** / **Note**; tap a highlight to edit it.
5. EPUBs from other apps can be opened with "Open with Toleo". These are read locally and never synced.
6. Kindle highlights: under Account & devices, **Import Kindle highlights** and pick one or more Bookcision exports of the Kindle Notebook (read.amazon.com/notebook; Amazon-bought books only). Books that appear in several files are merged, and single highlights can be unticked under **Review highlights**. Each Kindle book is matched to a library book by title, which you can change. Every highlight is located by fuzzy-matching its text in the EPUB, since Kindle locations don't map to EPUB positions, and saved as a tolino highlight with its Kindle note. Running it again skips highlights that are already there.
7. Reading statistics: under Account & devices, **Reading statistics** shows time, speed, streaks and books per month or year, every reading session, and the full activity log.
8. Backup: under Account & devices, **Save backup** writes a ZIP file wherever you choose, and **Restore** merges one back in, on this phone or (after signing in) a new one.

Positions are saved locally as you read and pushed when you leave a book, on pull-to-refresh, and every 30 minutes.

## Known limits

- Adobe DRM and Readium LCP titles are listed but can't be opened (licensed SDK needed); their positions still sync.
- PDFs open in the system PDF viewer.
- Highlight colours are local only; tolino has no colour field.
- Kindle import needs the same edition, or at least the same wording: a translation won't match. Kindle notes without a highlight, and bookmarks, are skipped because tolino needs a text range. DRM-protected tolino books can't be read, so they can't receive imported highlights.
- Page-flip animation is still a bit glitchy and applies only to taps and volume keys; swiping uses Readium's slide.

## Activity log and backups

Everything Toleo records stays on the phone, in `activity.db`, separate from the library database so that signing out doesn't clear it. `reading_session` has one row per stretch of reading (book, start, end, time zone, active time, measured text, progress); `event` has everything else, including each page with how long it was open, searches, highlights, downloads and syncs.

A page counts as reading time for up to five minutes, since the reader keeps the display on. Speed uses only pages read straight through; jumps, turning back and flicking don't count, and PDFs have no measurable text. A book counts as finished when it is marked as finished in Toleo.

A backup holds JSON files (`sessions.jsonl` and `events.jsonl` have one object per line, for use in other tools) plus the EPUBs opened from other apps. It never contains the sign-in or the shop login. It isn't encrypted, and it does include notes and search terms.

## Layout

```
app/src/main/java/de/freal/toleo/
  tolino/     partner config, OAuth (WebView token client), REST API, diagnostics
  db/         Room entities and DAOs
  sync/       SyncEngine (sync-data patches) and SyncWorker
  position/   TextIndex/TolinoPoint (point paths ↔ text offsets), PositionMapper (↔ Readium Locator)
  library/    library/reading repositories, DRM detection, Readium opener
  reader/     ReaderActivity, ReaderScreen, page flip, preferences
  stats/      activity log, reading recorder, statistics
  backup/     backup file and restore rules
  kindle/     Bookcision export parsers, highlight importer
  ui/         login, library, account, statistics, Kindle import screens
app/src/main/assets/partners.json   partner URLs and IDs (edit here when they change)
```

## Acknowledgements

Toleo wouldn't exist without the people who figured out the tolino cloud API and shared it:

- **[Christian Weiske (cweiske)](https://github.com/cweiske/tolino-api-docs)**: the [Tolino cloud API documentation](http://cweiske.de/tolino-api-docs.htm), including the `sync-data` patch format and the login and sync sequences.
- **[darkphoenix/tolino-calibre-sync](https://github.com/darkphoenix/tolino-calibre-sync)**: `tolinocloud.py`, the web reader client this app's partner OAuth settings, device registration and download flow come from.
- **[ImamAzim/pytolino](https://github.com/ImamAzim/pytolino)**: a current web reader client covering token refresh, collections, the finished state and downloads.
- **[moritzkeller12-beep/calibre-tolinocloud-Plugin#28](https://github.com/moritzkeller12-beep/calibre-tolinocloud-Plugin/pull/28)** and **[TheBlackPrism/Retrospine#2](https://github.com/TheBlackPrism/Retrospine/pull/2)**: recent findings on the shared web reader login.

Rendering is done by the [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit).
