package de.freal.toleo.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.freal.toleo.AppContainer
import de.freal.toleo.db.AnnotationEntity
import de.freal.toleo.db.AnnotationType
import de.freal.toleo.library.EpubMeta
import de.freal.toleo.library.LibraryRepository
import de.freal.toleo.library.UploadWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import de.freal.toleo.popular.PopularHighlight
import de.freal.toleo.popular.PopularHighlights
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.EventType
import de.freal.toleo.stats.Place
import de.freal.toleo.stats.ReadingRecorder
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import de.freal.toleo.tolino.NeedsLoginException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.stateIn
import kotlin.math.roundToInt
import org.readium.r2.shared.publication.services.positionsByReadingOrder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.locateProgression
import org.readium.r2.shared.publication.services.search.search
import org.readium.r2.shared.util.getOrElse
import kotlin.math.abs

enum class ReaderPanel { CONTENTS, HIGHLIGHTS, BOOKMARKS, SEARCH }

/** Shown in the bottom bar while the chrome is visible. Nulls are not known yet. */
data class PageInfo(
    /** Readium's fixed book pages (positions), independent of font size. */
    val page: Int? = null,
    val totalPages: Int? = null,
    /** Screen pages after the current one in this chapter (each side of an open book counts). */
    val chapterPagesLeft: Int? = null,
    val chapterSecondsLeft: Int? = null,
)

data class TocEntry(val link: Link, val title: String, val depth: Int)

/** Popular highlights as the reader shows them; [book] is the last result, kept while a refresh runs. */
data class PopularUi(
    val enabled: Boolean = false,
    val loading: Boolean = false,
    val book: de.freal.toleo.popular.PopularBook? = null,
    val error: String? = null,
)

/** The upload confirmation; [meta] is null when the book's metadata can't be edited (it is then only confirmed). */
data class UploadPrompt(val meta: EpubMeta?)

class ReaderViewModel(
    private val container: AppContainer,
    val session: ReaderSession,
    val prefsStore: ReaderPrefsStore,
) : ViewModel() {
    private val pubId = session.book.publicationId
    private val reading = container.reading
    private var navigator: EpubNavigatorFragment? = null
    private var navigatorJobs: List<Job> = emptyList()

    // Cloud books show the library's title, which follows "Edit details" (that doesn't rewrite the downloaded
    // file). Local-only books are named after their file there, so the book's own title reads better.
    val title: String =
        if (session.book.publicationId.startsWith(LibraryRepository.LOCAL_PREFIX)) session.publication.metadata.title ?: session.book.title
        else session.book.title.ifBlank { null } ?: session.publication.metadata.title ?: "Book"
    val toc: List<TocEntry> = flattenToc(session.publication.tableOfContents.ifEmpty { session.publication.readingOrder })

    val locator = MutableStateFlow(session.initialLocator)

    /**
     * Body-text line height in CSS px (= dp) of the current chapter, 0 until measured. The reader
     * sizes the page area to a whole number of lines so the leftover space is split evenly between
     * top and bottom instead of collecting under the last line.
     */
    val lineHeightDp = MutableStateFlow(0f)

    private val chapterLayout = MutableStateFlow<ChapterLayout?>(null)
    private val positionCount = MutableStateFlow<Int?>(null)

    /** Readium positions in each reading-order resource, once loaded; they weigh each resource by its length. */
    private var positionsPerResource: List<Int>? = null

    val pageInfo: kotlinx.coroutines.flow.StateFlow<PageInfo> = kotlinx.coroutines.flow.combine(
        locator, chapterLayout, positionCount,
    ) { loc, layout, total ->
        val cps = prefsStore.readingCps
        val pagesLeft = layout?.let { (it.screens - it.screen - 1).coerceAtLeast(0) * it.columns }
        PageInfo(
            page = loc?.locations?.position,
            totalPages = total,
            chapterPagesLeft = pagesLeft,
            chapterSecondsLeft = layout?.let { l ->
                // Rest of the current screen counts as half read.
                val screensLeft = (l.screens - l.screen - 1).coerceAtLeast(0) + 0.5
                (screensLeft * l.charsPerScreen / cps).roundToInt()
            },
        )
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, PageInfo())

    /** Layout of the current chapter as measured in the WebView. */
    private data class ChapterLayout(val href: String, val screens: Int, val screen: Int, val columns: Int, val chars: Int) {
        val charsPerScreen: Double get() = chars.toDouble() / screens
    }

    /** When the current screen was first shown, for learning the reading speed. */
    private var screenShownAt = 0L
    val chromeVisible = MutableStateFlow(true)

    /** Times the current sitting; five minutes of it put the book on "Also reading". */
    val sitting = ReadingSitting()

    /** Measures this reading for the activity log and the statistics. */
    val recorder = ReadingRecorder(
        pubId, title, session.book.authors, session.book.format,
        settings = {
            prefsStore.current.value.let { p ->
                de.freal.toleo.stats.detailJson(
                    "fontSize" to p.fontSize, "lineHeight" to p.lineHeight, "theme" to p.theme.name,
                    "pageLayout" to p.pageLayout.name, "scroll" to p.scroll,
                )
            }
        },
    )

    suspend fun markRead() {
        if (!movedToCloud) container.library.markRead(pubId)
    }
    val panel = MutableStateFlow<ReaderPanel?>(null)
    val settingsOpen = MutableStateFlow(false)
    val editing = MutableStateFlow<AnnotationEntity?>(null)
    val message = MutableStateFlow<String?>(null)

    /** Local-only books (opened from another app) can be uploaded to the tolino cloud from the menu. */
    val isLocal = pubId.startsWith(LibraryRepository.LOCAL_PREFIX)
    val uploading = MutableStateFlow(false)

    /** Set when the upload prompt is showing. [UploadPrompt.meta] is null if the metadata can't be edited. */
    val uploadPrompt = MutableStateFlow<UploadPrompt?>(null)

    /** True once the book has moved to the cloud; the screen then closes the reader. */
    val uploaded = MutableStateFlow(false)

    /** After the upload this book's reading state lives under a new id, so nothing is saved under [pubId] any more. */
    @Volatile private var movedToCloud = false

    val annotations: StateFlow<List<AnnotationEntity>> = reading.observeAnnotations(pubId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val highlights = MutableStateFlow<List<AnnotationEntity>>(emptyList())
    val bookmarks = MutableStateFlow<List<AnnotationEntity>>(emptyList())

    val popular = MutableStateFlow(PopularUi())

    /** The popular highlight the reader tapped, shown in a dialog. */
    val popularSelected = MutableStateFlow<PopularHighlight?>(null)
    private var popularJob: Job? = null

    /** Page bookmark at the current page, if any. */
    val currentDogear: StateFlow<AnnotationEntity?> = combine(annotations, locator) { list, loc ->
        loc ?: return@combine null
        list.firstOrNull { it.type == AnnotationType.DOGEAR && it.locator()?.let { d -> samePage(d, loc) } == true }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch {
            val counts = runCatching { session.publication.positionsByReadingOrder().map { it.size } }.getOrNull()
            positionsPerResource = counts
            positionCount.value = counts?.sum()
            // The first locator may have arrived before the counts; show its weighted progress right away.
            locator.value = locator.value?.withTotalProgression()
        }
        viewModelScope.launch {
            annotations.collect { list ->
                highlights.value = list.filter { it.type == AnnotationType.HIGHLIGHT }
                bookmarks.value = list.filter { it.type == AnnotationType.DOGEAR }
                resolveMissingLocators(list)
            }
        }
        viewModelScope.launch { container.library.markOpened(pubId) }
        viewModelScope.launch {
            prefsStore.current.map { it.popularHighlights }.distinctUntilChanged().collect { on ->
                popular.update { it.copy(enabled = on) }
                if (on) loadPopular(force = false) else popularJob?.cancel()
            }
        }
    }

    /**
     * Shows the cached popular highlights, and asks Wikiquote when there are none yet, they are
     * stale, or [force] is set (the refresh button).
     */
    fun loadPopular(force: Boolean) {
        if (popularJob?.isActive == true) return
        popularJob = viewModelScope.launch {
            val cached = container.popular.cached(pubId)
            if (cached != null) popular.update { it.copy(book = cached) }
            if (!force && cached != null && !cached.isStale()) return@launch
            popular.update { it.copy(loading = true, error = null) }
            try {
                val meta = session.publication.metadata
                val authors = meta.authors.map { it.name }.ifEmpty { session.book.authors.split(", ") }
                val lang = PopularHighlights.languageOf(meta.languages + session.book.language)
                val book = container.popular.refresh(pubId, title, authors, lang, session.mapper)
                popular.update { it.copy(loading = false, book = book) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                popular.update { it.copy(loading = false) }
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "popular highlights", e)
                popular.update { it.copy(loading = false, error = "Couldn't reach Wikiquote") }
            }
        }
    }

    /** Makes a popular highlight one of the reader's own (synced like any other). */
    fun highlightPopular(p: PopularHighlight) {
        popularSelected.value = null
        val loc = runCatching { Locator.fromJSON(JSONObject(p.locatorJson)) }.getOrNull() ?: return
        viewModelScope.launch { reading.addHighlight(pubId, loc, p.start, p.end, p.progression, HighlightColors.first(), null) }
    }

    val search = MutableStateFlow(SearchUi())
    private var searchJob: Job? = null

    /** The search hit last jumped to, marked in the text until the search is cleared. */
    private val searchMark = MutableStateFlow<SearchHit?>(null)

    /** Searches the whole book for [query] (case and accents ignored); hits appear as they are found. */
    fun search(query: String) {
        val q = query.trim()
        searchJob?.cancel()
        searchMark.value = null
        if (q.isEmpty()) { search.value = SearchUi(); return }
        ActivityLog.log(EventType.SEARCH, pubId, "query" to q)
        search.value = SearchUi(query = q, running = true)
        val tocHrefs = toc.map { it.link.url().toString() to it.title }
        searchJob = viewModelScope.launch {
            val pub = session.publication
            val iterator = pub.search(q) ?: run {
                search.update { it.copy(running = false, error = "This book can't be searched") }
                return@launch
            }
            try {
                var id = 0
                while (true) {
                    val page = iterator.next().getOrElse { e ->
                        android.util.Log.w(TAG, "search: ${e.message}")
                        search.update { it.copy(error = "Search stopped early") }
                        null
                    } ?: break
                    val hits = page.locators.map { loc ->
                        SearchHit(
                            id = id++,
                            before = BookSearch.trimBefore(loc.text.before),
                            match = loc.text.highlight.orEmpty(),
                            after = BookSearch.trimAfter(loc.text.after),
                            chapter = loc.title ?: BookSearch.chapterFor(loc.href.toString(), tocHrefs),
                            locatorJson = loc.toJSON().toString(),
                        )
                    }
                    val all = search.value.hits + hits
                    if (all.size >= BookSearch.MAX_HITS) {
                        search.update { it.copy(hits = all.take(BookSearch.MAX_HITS), truncated = true) }
                        break
                    }
                    search.update { it.copy(hits = all) }
                }
            } finally {
                iterator.close()
                search.update { it.copy(running = false) }
            }
        }
    }

    fun goTo(hit: SearchHit) {
        val loc = runCatching { Locator.fromJSON(JSONObject(hit.locatorJson)) }.getOrNull() ?: return
        searchMark.value = hit
        markJump(); navigator?.go(loc, animated = false)
        closePanelOnCompact()
    }

    fun goTo(p: PopularHighlight) {
        val loc = runCatching { Locator.fromJSON(JSONObject(p.locatorJson)) }.getOrNull() ?: return
        markJump(); navigator?.go(loc, animated = false)
        closePanelOnCompact()
    }

    @OptIn(FlowPreview::class)
    fun attach(nav: EpubNavigatorFragment) {
        if (navigator === nav) return
        navigatorJobs.forEach { it.cancel() }
        navigator = nav

        // Edge taps turn pages (through [turn], so the flip animation can snapshot first); centre toggles chrome.
        nav.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                val width = nav.publicationView.width.toFloat()
                val edge = maxOf(width * 0.28f, 80f)
                val paged = !prefsStore.current.value.scroll
                when {
                    paged && event.point.x < edge -> turn(forward = false)
                    paged && event.point.x > width - edge -> turn(forward = true)
                    else -> chromeVisible.value = !chromeVisible.value
                }
                return true
            }
        })
        nav.addDecorationListener(GROUP, object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                editing.value = annotations.value.firstOrNull { it.id == event.decoration.id }
                if (editing.value != null) popularSelected.value = null
                return editing.value != null
            }
        })
        nav.addDecorationListener(POPULAR_GROUP, object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                // Readium activates only the first group hit, and that can be this one. An own highlight on
                // the same text wins: it has the note, colour and delete. The quote stays in the panel.
                val p = popular.value.book?.items?.firstOrNull { it.id == event.decoration.id } ?: return false
                val own = annotations.value.firstOrNull { it.type == AnnotationType.HIGHLIGHT && overlaps(it, p) }
                if (own != null) {
                    popularSelected.value = null
                    editing.value = own
                } else if (editing.value == null) {
                    popularSelected.value = p
                }
                return true
            }
        })

        navigatorJobs = listOf(
            viewModelScope.launch { nav.currentLocator.collect { locator.value = it.withTotalProgression() } },
            viewModelScope.launch { nav.currentLocator.debounce(1500).collect { persistPosition(it) } },
            viewModelScope.launch { nav.currentLocator.debounce(250).collect { measureLineHeight(nav) } },
            viewModelScope.launch {
                annotations.collect { list ->
                    nav.applyDecorations(
                        list.filter { it.type == AnnotationType.HIGHLIGHT }.mapNotNull { a ->
                            val loc = a.locator() ?: return@mapNotNull null
                            Decoration(id = a.id, locator = loc, style = Decoration.Style.Highlight(tint = a.color, isActive = !a.note.isNullOrBlank()))
                        },
                        GROUP,
                    )
                }
            },
            viewModelScope.launch {
                combine(popular, prefsStore.current.map { it.theme.isDark }.distinctUntilChanged()) { p, dark -> p to dark }
                    .collect { (p, dark) ->
                        val style = PopularHighlightStyle.forTheme(dark)
                        val items = if (p.enabled) p.book?.items.orEmpty() else emptyList()
                        nav.applyDecorations(
                            items.mapNotNull { h ->
                                val loc = runCatching { Locator.fromJSON(JSONObject(h.locatorJson)) }.getOrNull() ?: return@mapNotNull null
                                Decoration(id = h.id, locator = loc, style = style)
                            },
                            POPULAR_GROUP,
                        )
                    }
            },
            viewModelScope.launch {
                searchMark.collect { hit ->
                    val loc = hit?.let { runCatching { Locator.fromJSON(JSONObject(it.locatorJson)) }.getOrNull() }
                    nav.applyDecorations(
                        listOfNotNull(loc?.let { Decoration(id = "search", locator = it, style = Decoration.Style.Underline(tint = SEARCH_TINT)) }),
                        SEARCH_GROUP,
                    )
                }
            },
        )
    }

    fun detach() {
        navigatorJobs.forEach { it.cancel() }
        navigatorJobs = emptyList()
        navigator = null
    }

    /** Saves the current position immediately (called when the reader goes to background). */
    fun flushPosition() {
        val loc = navigator?.currentLocator?.value ?: return
        container.appScope.launch { persistPosition(loc) }
    }

    /** First settled locator after opening; positions only sync once the reader moves away from it. */
    private var openedAt: Locator? = null
    private var moved = false

    /** Opens the upload prompt, filled with the book's current metadata. */
    fun requestUpload() {
        if (!isLocal || uploading.value) return
        viewModelScope.launch { uploadPrompt.value = UploadPrompt(container.library.localMeta(pubId)) }
    }

    fun cancelUpload() { uploadPrompt.value = null }

    /** Share of the upload sent so far, shown on the upload button while [uploading]; null when it can't be told. */
    val uploadProgress = MutableStateFlow<Float?>(null)

    /**
     * Uploads this local book (with [edits] to its metadata and [cover] as its cover, if any) in the
     * background and moves its reading state to the cloud copy. The position is saved first; from then on
     * nothing more is saved under [pubId], as the state is about to move.
     */
    fun upload(edits: EpubMeta?, cover: android.net.Uri?) {
        if (!isLocal || uploading.value) return
        uploadPrompt.value = null
        uploading.value = true
        uploadProgress.value = 0f
        container.appScope.launch {
            try {
                navigator?.currentLocator?.value?.let { persistPosition(it) }
                movedToCloud = true
                val coverFile = cover?.let { container.library.stageCover(it) }
                val appContext = container.appContext
                val id = UploadWorker.enqueueLocal(appContext, pubId, session.book.title, edits, coverFile)
                message.value = "Uploading in the background. You can leave the book; the notification shows the progress."
                WorkManager.getInstance(appContext).getWorkInfoByIdFlow(id).collect { info ->
                    when (info?.state) {
                        WorkInfo.State.RUNNING -> uploadProgress.value =
                            info.progress.getFloat(UploadWorker.KEY_PROGRESS, 0f).takeIf { it >= 0f }
                        WorkInfo.State.SUCCEEDED -> { uploaded.value = true; throw CancellationException() }
                        WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                            movedToCloud = false
                            message.value = "Upload failed: " + (info.outputData.getString(UploadWorker.KEY_ERROR) ?: "cancelled")
                            throw CancellationException()
                        }
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                // The upload ended; stop following it.
            } catch (e: Exception) {
                movedToCloud = false
                message.value = "Upload failed: ${e.message}"
            } finally {
                uploading.value = false
                uploadProgress.value = null
            }
        }
    }

    private suspend fun persistPosition(loc: Locator) {
        if (movedToCloud) return
        val start = openedAt ?: loc.also { openedAt = it }
        if (!moved && (loc.href != start.href || abs((loc.locations.progression ?: 0.0) - (start.locations.progression ?: 0.0)) > 1e-4)) {
            moved = true
        }
        val tolino = runCatching { session.mapper.positionFor(loc) }.getOrNull()
        android.util.Log.d(TAG, "position ${loc.href} prog=${loc.locations.progression} total=${loc.locations.totalProgression} pos=${loc.locations.position} moved=$moved → $tolino")
        reading.savePosition(pubId, loc.withTotalProgression(), tolino, moved)
    }

    /**
     * Sets `totalProgression` from the position in the current resource, weighted by resource length
     * (see [weightedProgression]). Readium's own value moves in whole positions, so it sticks at a chapter's
     * start value for a while; until the counts are loaded, it is kept as it is.
     */
    private fun Locator.withTotalProgression(): Locator {
        val counts = positionsPerResource ?: return this
        val index = session.publication.readingOrder.indexOfFirst { it.url().toString() == href.toString() }
        val total = weightedProgression(counts, index, locations.progression ?: 0.0) ?: return this
        return copy(locations = locations.copy(totalProgression = total))
    }

    fun highlightSelection(color: Int, withNote: Boolean) {
        val nav = navigator ?: return
        viewModelScope.launch {
            val selection = nav.currentSelection() ?: return@launch
            val pageProgress = selection.locator.locations.totalProgression
            val mapped = runCatching { session.mapper.rangeFor(selection.locator) }.getOrNull()
            val created = if (mapped != null) {
                reading.addHighlight(pubId, mapped.locator, mapped.start, mapped.end, pageProgress, color, null)
            } else {
                // Could not match the quote in the resource: keep a page-level anchor so it still syncs.
                val pos = session.mapper.positionFor(selection.locator) ?: selection.locator.href.toString()
                reading.addHighlight(pubId, selection.locator, pos, pos, pageProgress, color, null)
            }
            nav.clearSelection()
            if (withNote) editing.value = created
        }
    }

    fun toggleBookmark() {
        val loc = locator.value ?: return
        viewModelScope.launch {
            val existing = currentDogear.value
            if (existing != null) {
                reading.deleteAnnotation(existing.id)
            } else {
                reading.addDogear(pubId, loc, session.mapper.positionFor(loc), session.mapper.excerptAt(loc))
            }
        }
    }

    fun saveAnnotation(id: String, note: String?, color: Int) {
        viewModelScope.launch { reading.updateAnnotation(id, note, color) }
        editing.value = null
    }

    fun deleteAnnotation(id: String) {
        viewModelScope.launch { reading.deleteAnnotation(id) }
        editing.value = null
    }

    fun goTo(annotation: AnnotationEntity) {
        val loc = annotation.locator() ?: run { message.value = "Position not available in this edition"; return }
        markJump(); navigator?.go(loc, animated = false)
        closePanelOnCompact()
    }

    fun goTo(link: Link) {
        markJump(); navigator?.go(link, animated = false)
        closePanelOnCompact()
    }

    fun seek(totalProgression: Double) {
        viewModelScope.launch {
            session.publication.locateProgression(totalProgression)?.let { markJump(); navigator?.go(it, animated = false) }
        }
    }

    /**
     * Where the reader was before jumping away (slider, search, contents, highlights, bookmarks).
     * Set by the first jump only, so a chain of jumps still leads back to the original page; page
     * turns keep it. Cleared once used; it lives as long as this reader.
     */
    val returnPoint = MutableStateFlow<Locator?>(null)

    private fun markJump() {
        logJump()
        if (returnPoint.value == null) returnPoint.value = locator.value
    }

    private fun logJump() {
        recorder.jump()
        ActivityLog.log(EventType.JUMP, pubId)
    }

    fun returnToPoint() {
        val loc = returnPoint.value ?: return
        returnPoint.value = null
        logJump()
        navigator?.go(loc, animated = false)
    }

    /** Requests for the UI to run the flip animation; true = forward. */
    val flipRequests = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)

    /** Turns a page using the configured animation. */
    fun turn(forward: Boolean) {
        when (prefsStore.current.value.pageTurn) {
            PageTurn.FLIP -> if (navigator != null) flipRequests.tryEmit(forward)
            PageTurn.SLIDE -> navigate(forward, animated = true)
            PageTurn.NONE -> navigate(forward, animated = false)
        }
    }

    /** Moves one page; false at the start/end of the book. */
    fun navigate(forward: Boolean, animated: Boolean): Boolean {
        val nav = navigator ?: return false
        return if (forward) nav.goForward(animated) else nav.goBackward(animated)
    }

    /** The view showing the publication, for the flip animation's snapshot. */
    fun publicationView(): android.view.View? = navigator?.publicationView

    fun updatePrefs(transform: (ReaderPrefs) -> ReaderPrefs) = prefsStore.update(transform)

    fun submitPreferences(readerWidthDp: Int) {
        val nav = navigator ?: return
        nav.submitPreferences(prefsStore.current.value.toEpub(readerWidthDp))
        // Text size / spacing changes don't always move the locator; re-measure once CSS applied.
        viewModelScope.launch { delay(400); measureLineHeight(nav) }
    }

    private suspend fun measureLineHeight(nav: EpubNavigatorFragment) {
        if (navigator !== nav) return
        val raw = runCatching { nav.evaluateJavascript(MEASURE_JS) }.getOrNull() ?: return
        val obj = runCatching {
            val text = kotlinx.serialization.json.Json.parseToJsonElement(raw).let {
                if (it is kotlinx.serialization.json.JsonPrimitive) kotlinx.serialization.json.Json.parseToJsonElement(it.content) else it
            }
            text as kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return
        fun num(key: String) = (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()

        val lh = num("lh")?.toFloat() ?: 0f
        if (lh > 4f && kotlin.math.abs(lh - lineHeightDp.value) > 0.1f) lineHeightDp.value = lh

        val href = locator.value?.href?.toString() ?: return
        val screens = num("total")?.toInt()?.coerceAtLeast(1) ?: return
        val layout = ChapterLayout(
            href = href,
            screens = screens,
            screen = (num("cur")?.toInt() ?: 0).coerceIn(0, screens - 1),
            columns = (num("cols")?.toInt() ?: 1).coerceIn(1, 2),
            chars = num("chars")?.toInt() ?: 0,
        )
        locator.value?.let { loc ->
            val index = session.publication.readingOrder.indexOfFirst { it.url().toString() == href }
            // The view may have moved on to another chapter while it was measured; the next call reports that one.
            if (index >= 0 && loc.href.toString() == href) {
                recorder.show(Place(index, loc.locations.progression ?: 0.0, layout.chars, loc.locations.totalProgression))
            }
        }
        learnSpeed(chapterLayout.value, layout)
        chapterLayout.value = layout
    }

    /**
     * Learns characters per second from forward turns of exactly one screen. Turns much faster or
     * slower than the current estimate (skimming, putting the phone down) are ignored, and each
     * accepted turn moves the estimate only a little.
     */
    private fun learnSpeed(previous: ChapterLayout?, now: ChapterLayout) {
        val t = android.os.SystemClock.elapsedRealtime()
        val shownAt = screenShownAt
        val moved = previous == null || previous.href != now.href || previous.screen != now.screen
        if (!moved) return // same screen measured again (e.g. after a settings change)
        screenShownAt = t
        if (previous == null || previous.href != now.href || now.screen != previous.screen + 1) return
        if (shownAt == 0L || previous.chars == 0) return
        val seconds = (t - shownAt) / 1000.0
        val current = prefsStore.readingCps.toDouble()
        val expected = previous.charsPerScreen / current
        if (seconds < expected / 3 || seconds > expected * 3 || seconds < 2) return
        val sample = (previous.charsPerScreen / seconds).coerceIn(4.0, 80.0)
        prefsStore.readingCps = (current * 0.85 + sample * 0.15).toFloat()
    }

    /** Time away from the book doesn't count as reading. */
    fun pauseReadingClock() { screenShownAt = 0L }
    fun resumeReadingClock() { screenShownAt = android.os.SystemClock.elapsedRealtime() }

    private fun closePanelOnCompact() { panel.value = null }

    private suspend fun resolveMissingLocators(list: List<AnnotationEntity>) {
        for (a in list.filter { it.locatorJson == null }) {
            val loc = runCatching {
                when (a.type) {
                    AnnotationType.HIGHLIGHT -> session.mapper.highlightLocator(a.startPosition, a.endPosition, a.text)
                    AnnotationType.DOGEAR -> session.mapper.locatorFor(a.startPosition, a.progress)
                }
            }.getOrNull() ?: continue
            reading.saveResolvedLocator(a.id, loc)
        }
    }

    /** Whether own highlight [a] covers some of the text of popular highlight [p], in the same resource. */
    private fun overlaps(a: AnnotationEntity, p: PopularHighlight): Boolean {
        val own = a.locator() ?: return false
        val pop = runCatching { Locator.fromJSON(JSONObject(p.locatorJson)) }.getOrNull() ?: return false
        if (own.href.toString() != pop.href.toString()) return false
        return textsOverlap(own.text.highlight ?: a.text, p.text)
    }

    private fun samePage(a: Locator, b: Locator): Boolean {
        val pa = a.locations.position
        val pb = b.locations.position
        if (pa != null && pb != null) return pa == pb
        return a.href == b.href && abs((a.locations.progression ?: 0.0) - (b.locations.progression ?: 0.0)) < 0.02
    }

    private fun flattenToc(links: List<Link>, depth: Int = 0): List<TocEntry> = links.flatMap { link ->
        listOf(TocEntry(link, link.title ?: link.url().toString(), depth)) + flattenToc(link.children, depth + 1)
    }

    override fun onCleared() {
        detach()
    }

    companion object {
        /** Line height of the first real paragraph (body text), in CSS px. */
        /**
         * Body line height (first real paragraph, CSS px), number of screens in the chapter, the
         * current screen, columns per screen, and the chapter's text length.
         */
        private const val MEASURE_JS = """(function(){var ps=document.querySelectorAll('p');var el=null;for(var i=0;i<ps.length&&i<300;i++){if(ps[i].textContent.length>120){el=ps[i];break;}}el=el||document.body;var lh=parseFloat(getComputedStyle(el).lineHeight);var se=document.scrollingElement||document.documentElement;var w=window.innerWidth||1;var total=Math.max(1,Math.round(se.scrollWidth/w));var cur=Math.round(se.scrollLeft/w);var cols=parseInt(getComputedStyle(document.documentElement).columnCount)||1;var chars=(document.body&&document.body.innerText||'').length;return JSON.stringify({lh:isFinite(lh)?lh:0,total:total,cur:cur,cols:cols,chars:chars});})()"""
        const val GROUP = "highlights"
        const val POPULAR_GROUP = "popular"
        const val SEARCH_GROUP = "search"
        private const val SEARCH_TINT = 0xFFE53935.toInt()
        private const val TAG = "ToleoReader"
    }
}

fun AnnotationEntity.locator(): Locator? =
    locatorJson?.let { runCatching { Locator.fromJSON(JSONObject(it)) }.getOrNull() }

/**
 * Progress through the whole book at [progression] (0..1) within reading-order resource [index], where
 * [positionsPerResource] holds each resource's Readium position count (about one per KB of text): the
 * positions before it plus the read share of its own, over all of them. Null if [index] is out of range
 * or the book has no positions.
 */
internal fun weightedProgression(positionsPerResource: List<Int>, index: Int, progression: Double): Double? {
    if (index !in positionsPerResource.indices) return null
    val total = positionsPerResource.sum()
    if (total <= 0) return null
    val before = positionsPerResource.subList(0, index).sum()
    return ((before + progression.coerceIn(0.0, 1.0) * positionsPerResource[index]) / total).coerceIn(0.0, 1.0)
}

/**
 * Whether two highlighted passages from the same resource share text: one contains the other, or
 * the end of one runs into the start of the other by at least [minOverlap] characters. Whitespace
 * is collapsed first, since a selection and the matcher may differ there.
 */
internal fun textsOverlap(a: String?, b: String?, minOverlap: Int = 12): Boolean {
    fun norm(s: String) = s.replace(Regex("\\s+"), " ").trim()
    val x = norm(a ?: return false)
    val y = norm(b ?: return false)
    if (x.isEmpty() || y.isEmpty()) return false
    if (x in y || y in x) return true
    val max = minOf(x.length, y.length)
    for (n in max downTo minOverlap) {
        if (x.endsWith(y.substring(0, n)) || y.endsWith(x.substring(0, n))) return true
    }
    return false
}
