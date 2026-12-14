package de.freal.toleo.pdf

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Most a page is magnified by pinching. */
private const val MAX_ZOOM = 5f

/** Narrowest the continuous-scroll pages get when pinched out: a quarter of the screen width. */
private const val MIN_SCROLL_ZOOM = 0.25f

/** Double-tap zoom. */
private const val DOUBLE_TAP_ZOOM = 2.5f

/** Cap on a rendered page's pixels (~48 MB as ARGB), so zooming far into a large page can't exhaust memory. */
private const val MAX_RENDER_PIXELS = 12_000_000L

@Composable
fun PdfReaderScreen(vm: PdfReaderViewModel, onClose: () -> Unit, onOpenElsewhere: () -> Unit) {
    val state by vm.state.collectAsState()
    val doc = state.document
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            state.error != null -> Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.error!!, color = Color.White)
                TextButton(onClick = onClose) { Text("Back to library") }
            }
            doc == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            doc.pageCount == 0 -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This PDF has no pages.", color = Color.White)
                TextButton(onClick = onClose) { Text("Back to library") }
            }
            else -> Reader(vm, doc, state.title, state.initialPage, onClose, onOpenElsewhere)
        }
    }
}

@Composable
private fun Reader(
    vm: PdfReaderViewModel,
    doc: PdfDocument,
    title: String,
    initialPage: Int,
    onClose: () -> Unit,
    onOpenElsewhere: () -> Unit,
) {
    val layout by vm.layout.collectAsState()
    val rtl by vm.rightToLeft.collectAsState()
    val chromeVisible by vm.chromeVisible.collectAsState()
    // The last page shown; survives layout switches and rotation, so the reader stays on it.
    var page by rememberSaveable { mutableIntStateOf(initialPage) }
    val scope = rememberCoroutineScope()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (layout == PdfLayout.SCROLL) {
            val list = rememberLazyListState(initialFirstVisibleItemIndex = page)
            LaunchedEffect(list) {
                snapshotFlow { list.firstVisibleItemIndex }.collect {
                    page = it
                    vm.savePage(it)
                }
            }
            ScrollView(
                doc,
                list,
                initialScale = vm.scrollZoom,
                onScaleSettled = vm::setScrollZoom,
                onTap = { vm.chromeVisible.value = !chromeVisible },
            )
            Chrome(
                visible = chromeVisible,
                title = title,
                page = page,
                pageCount = doc.pageCount,
                layout = layout,
                rtl = rtl,
                onClose = onClose,
                onLayout = vm::setLayout,
                onRtl = vm::setRightToLeft,
                onOpenElsewhere = onOpenElsewhere,
                onSeek = { target -> scope.launch { list.scrollToItem(target) } },
            )
        } else {
            PagedReader(vm, doc, title, layout, rtl, chromeVisible, page, { page = it }, onClose, onOpenElsewhere)
        }
    }
}

/** The page-turning layouts: one page or a spread at a time, turned by swipe or by tapping the edges. */
@Composable
private fun BoxWithConstraintsScope.PagedReader(
    vm: PdfReaderViewModel,
    doc: PdfDocument,
    title: String,
    layout: PdfLayout,
    rtl: Boolean,
    chromeVisible: Boolean,
    page: Int,
    onPage: (Int) -> Unit,
    onClose: () -> Unit,
    onOpenElsewhere: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    run {
        val twoPages = when (layout) {
            PdfLayout.AUTO -> maxWidth >= maxHeight * 0.9f
            PdfLayout.SINGLE -> false
            PdfLayout.SPREAD -> true
            PdfLayout.SCROLL -> false
        }
        val spreads = remember(doc.pageCount, twoPages) { spreads(doc.pageCount, twoPages) }
        // A new pager per layout, opened on the spread holding the current page.
        key(twoPages) {
            val pager = rememberPagerState(initialPage = spreadOf(spreads, page)) { spreads.size }
            var zoomed by remember { mutableStateOf(false) }
            LaunchedEffect(pager.settledPage) {
                val shown = spreads[pager.settledPage].last()
                onPage(shown)
                vm.savePage(shown)
            }

            fun turn(by: Int) {
                val target = (pager.currentPage + by).coerceIn(0, spreads.size - 1)
                if (target != pager.currentPage) scope.launch { pager.animateScrollToPage(target) }
            }

            HorizontalPager(
                state = pager,
                userScrollEnabled = !zoomed,
                reverseLayout = rtl,
                beyondViewportPageCount = 1,
                key = { spreads[it].first() },
                modifier = Modifier.fillMaxSize(),
            ) { index ->
                SpreadView(
                    doc = doc,
                    pages = spreads[index],
                    rtl = rtl,
                    active = pager.settledPage == index,
                    onZoomed = { zoomed = it },
                    onTap = { x, width ->
                        // Outer thirds turn the page (mirrored for right-to-left), the middle shows the controls.
                        when {
                            zoomed -> vm.chromeVisible.value = !chromeVisible
                            x < width / 3f -> turn(if (rtl) 1 else -1)
                            x > width * 2f / 3f -> turn(if (rtl) -1 else 1)
                            else -> vm.chromeVisible.value = !chromeVisible
                        }
                    },
                )
            }

            Chrome(
                visible = chromeVisible,
                title = title,
                page = page,
                pageCount = doc.pageCount,
                layout = layout,
                rtl = rtl,
                onClose = onClose,
                onLayout = vm::setLayout,
                onRtl = vm::setRightToLeft,
                onOpenElsewhere = onOpenElsewhere,
                onSeek = { target -> scope.launch { pager.scrollToPage(spreadOf(spreads, target)) } },
            )
        }
    }
}

/**
 * All pages stacked top to bottom, all the same width. Pinch to zoom: below 1 the pages get narrower
 * (more of them on screen), above 1 the whole strip is magnified and one finger pans sideways and
 * scrolls (with fling) at the zoomed speed. Double-tap zooms in at that point, or back to the screen
 * width. A tap shows or hides the controls. The zoom starts at [initialScale]; [onScaleSettled] gets
 * it whenever a change settles, so it can be kept for the next PDF.
 */
@Composable
private fun ScrollView(
    doc: PdfDocument,
    list: LazyListState,
    initialScale: Float,
    onScaleSettled: (Float) -> Unit,
    onTap: () -> Unit,
) {
    var scale by remember { mutableFloatStateOf(initialScale.coerceIn(MIN_SCROLL_ZOOM, MAX_ZOOM)) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    var renderZoom by remember { mutableFloatStateOf(max(scale, 1f)) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    // Pages whose size isn't known yet get the first page's shape, so the list doesn't jump much as sizes come in.
    val firstAspect by produceState(0.7f, doc) { value = doc.pageSize(0).aspect }
    // Below 1 the pages are laid out narrower; above 1 they're magnified as a whole.
    val visual = max(scale, 1f)
    val fraction = min(scale, 1f)

    LaunchedEffect(scale) {
        delay(250)
        renderZoom = max(scale, 1f)
        onScaleSettled(scale)
    }

    fun clamp(o: Offset, s: Float): Offset {
        val v = max(s, 1f)
        val maxX = max(0f, box.width * (v - 1f) / 2f)
        val maxY = max(0f, box.height * (v - 1f) / 2f)
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }

    /** Moves the view by [dy] screen pixels: the list scrolls first, the zoom offset takes what's left at its ends. */
    fun scrollBy(dy: Float) {
        val v = max(scale, 1f)
        val consumed = -list.dispatchRawDelta(-dy / v) * v
        offset = clamp(offset.copy(y = offset.y + (dy - consumed)), scale)
    }

    /** Sets the zoom; a change in page width keeps the top page's visible part in place by scaling its scroll offset. */
    fun applyScale(newScale: Float) {
        val oldFraction = min(scale, 1f)
        val newFraction = min(newScale, 1f)
        if (newFraction != oldFraction) list.dispatchRawDelta(list.firstVisibleItemScrollOffset * (newFraction / oldFraction - 1f))
        scale = newScale
    }

    fun zoomTo(target: Float, focus: Offset) {
        val from = scale
        val startOffset = offset
        val c = focus - Offset(box.width / 2f, box.height / 2f)
        scope.launch {
            animate(0f, 1f) { t, _ ->
                val s = from + (target - from) * t
                val wanted = if (target > from) c - (c - startOffset) * (max(s, 1f) / max(from, 1f))
                    else startOffset * ((s - 1f) / (from - 1f)).coerceIn(0f, 1f)
                applyScale(s)
                offset = clamp(wanted, s)
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { box = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { pos -> if (scale > 1.01f || scale < 0.99f) zoomTo(1f, pos) else zoomTo(DOUBLE_TAP_ZOOM, pos) },
                    onTap = { onTap() },
                )
            }
            .pointerInput(Unit) {
                // Pinch at any time; while zoomed, one finger pans and scrolls here instead of in the list.
                val decay = exponentialDecay<Float>()
                awaitEachGesture {
                    // The Initial pass runs before the list's own scrolling, so a pinch doesn't also scroll it.
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val velocity = VelocityTracker()
                    var handled = false
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val fingers = event.changes.count { it.pressed }
                        if (fingers > 1 || scale > 1.01f) {
                            handled = true
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val newScale = (scale * zoom).coerceIn(MIN_SCROLL_ZOOM, MAX_ZOOM)
                            val c = if (centroid.isSpecified()) centroid - Offset(size.width / 2f, size.height / 2f) else Offset.Zero
                            val z = max(newScale, 1f) / max(scale, 1f)
                            val zoomed = c - (c - offset) * z
                            applyScale(newScale)
                            offset = clamp(Offset(zoomed.x + pan.x, zoomed.y), newScale)
                            scrollBy(pan.y)
                            event.changes.firstOrNull()?.let { velocity.addPointerInputChange(it) }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (handled && scale > 1.01f) {
                        val vy = velocity.calculateVelocity().y
                        scope.launch {
                            var last = 0f
                            androidx.compose.animation.core.AnimationState(0f, vy).animateDecay(decay) {
                                scrollBy(value - last)
                                last = value
                            }
                        }
                    }
                }
            },
    ) {
        LazyColumn(
            state = list,
            userScrollEnabled = scale <= 1.01f,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = visual
                    scaleY = visual
                    translationX = offset.x
                    translationY = offset.y
                },
        ) {
            items(doc.pageCount, key = { it }) { index ->
                val aspect by produceState(firstAspect, index, firstAspect) { value = doc.pageSize(index).aspect }
                val widthPx = (box.width * fraction).roundToInt()
                if (widthPx > 0) {
                    val heightPx = (widthPx / aspect).roundToInt()
                    with(density) {
                        PageImage(doc, index, widthPx, heightPx, renderZoom, Modifier.size(widthPx.toDp(), heightPx.toDp()))
                    }
                }
            }
        }
    }
}

/**
 * One spread (one or two pages), fitted to the screen. Pinch to zoom, drag to pan while zoomed,
 * double-tap to zoom in at that point or back out. Zoomed pages are rendered again at the new size
 * once the gesture settles, so they stay sharp.
 */
@Composable
private fun SpreadView(
    doc: PdfDocument,
    pages: List<Int>,
    rtl: Boolean,
    active: Boolean,
    onZoomed: (Boolean) -> Unit,
    onTap: (x: Float, width: Int) -> Unit,
) {
    val sizes by produceState<List<PageSize>?>(null, pages) { value = pages.map { doc.pageSize(it) } }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    var renderZoom by remember { mutableFloatStateOf(1f) }
    val scope = rememberCoroutineScope()

    // Leaving a spread zooms it back out, so it opens fitted when the reader returns to it.
    LaunchedEffect(active) {
        if (!active) {
            scale = 1f
            offset = Offset.Zero
        }
    }
    LaunchedEffect(active, scale > 1.01f) { if (active) onZoomed(scale > 1.01f) }
    LaunchedEffect(scale) {
        delay(250)
        renderZoom = scale
    }

    val ordered = if (rtl) pages.reversed() else pages
    val orderedSizes = sizes?.let { s -> if (rtl) s.reversed() else s }
    // Height that fits the whole spread on screen; each page is as wide as its aspect ratio allows at that height.
    val totalAspect = orderedSizes?.sumOf { it.aspect.toDouble() }?.toFloat() ?: 0f
    val fitHeight = if (totalAspect > 0f && box.width > 0) min(box.height.toFloat(), box.width / totalAspect) else 0f
    val contentWidth = fitHeight * totalAspect

    fun clamp(o: Offset, s: Float): Offset {
        val maxX = max(0f, (contentWidth * s - box.width) / 2f)
        val maxY = max(0f, (fitHeight * s - box.height) / 2f)
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }

    fun zoomTo(target: Float, focus: Offset) {
        val from = scale
        val startOffset = offset
        val center = Offset(box.width / 2f, box.height / 2f)
        val c = focus - center
        scope.launch {
            animate(0f, 1f) { t, _ ->
                val s = from + (target - from) * t
                // Keep the tapped point where it is while zooming in; centre again while zooming out.
                val wanted = if (target > from) c - (c - startOffset) * (s / from) else startOffset * ((s - 1f) / (from - 1f).coerceAtLeast(0.001f))
                scale = s
                offset = clamp(wanted, s)
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { box = it }
            .pointerInput(pages) {
                detectTapGestures(
                    onDoubleTap = { pos -> if (scale > 1.01f) zoomTo(1f, pos) else zoomTo(DOUBLE_TAP_ZOOM, pos) },
                    onTap = { pos -> onTap(pos.x, size.width) },
                )
            }
            .pointerInput(pages) {
                // Pinch at any time; one-finger drags only while zoomed, so the pager turns pages otherwise.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers > 1 || scale > 1.01f) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val newScale = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                            val c = if (centroid.isSpecified()) centroid - Offset(size.width / 2f, size.height / 2f) else Offset.Zero
                            val z = newScale / scale
                            offset = clamp(c - (c - offset) * z + pan, newScale)
                            scale = newScale
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (orderedSizes == null || fitHeight <= 0f) {
            CircularProgressIndicator(color = Color.White.copy(alpha = 0.5f))
        } else {
            val density = LocalDensity.current
            Row(
                Modifier.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            ) {
                ordered.forEachIndexed { i, index ->
                    val widthPx = fitHeight * orderedSizes[i].aspect
                    with(density) {
                        PageImage(doc, index, widthPx.roundToInt(), fitHeight.roundToInt(), renderZoom, Modifier.size(widthPx.toDp(), fitHeight.toDp()))
                    }
                }
            }
        }
    }
}

private fun Offset.isSpecified() = !x.isNaN() && !y.isNaN()

/** Page [index] rendered for [width]×[height] pixels times [zoom] (capped), shown in [modifier]'s size. */
@Composable
private fun PageImage(doc: PdfDocument, index: Int, width: Int, height: Int, zoom: Float, modifier: Modifier) {
    var bitmap by remember(index) { mutableStateOf<ImageBitmap?>(null) }
    val target = run {
        val wanted = (width * zoom.coerceAtLeast(1f)).roundToInt()
        val pixels = wanted.toLong() * (height * zoom.coerceAtLeast(1f)).toLong()
        if (pixels <= MAX_RENDER_PIXELS) wanted else (width * kotlin.math.sqrt(MAX_RENDER_PIXELS.toDouble() / (width.toLong() * height))).toInt()
    }.coerceAtLeast(1)
    LaunchedEffect(index, target) {
        if (bitmap?.width == target) return@LaunchedEffect
        bitmap = runCatching { doc.render(index, target).asImageBitmap() }.getOrNull() ?: bitmap
    }
    Box(modifier.background(Color.White)) {
        bitmap?.let { Image(it, contentDescription = "Page ${index + 1}", contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun Chrome(
    visible: Boolean,
    title: String,
    page: Int,
    pageCount: Int,
    layout: PdfLayout,
    rtl: Boolean,
    onClose: () -> Unit,
    onLayout: (PdfLayout) -> Unit,
    onRtl: (Boolean) -> Unit,
    onOpenElsewhere: () -> Unit,
    onSeek: (Int) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            var menu by remember { mutableStateOf(false) }
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to library") } },
                actions = {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Options") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            for (option in PdfLayout.entries) {
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    leadingIcon = { if (option == layout) Icon(Icons.Filled.Check, null) },
                                    onClick = { menu = false; onLayout(option) },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Right to left (manga)") },
                                leadingIcon = { if (rtl) Icon(Icons.Filled.Check, null) },
                                onClick = { menu = false; onRtl(!rtl) },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Open with another app") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                                onClick = { menu = false; onOpenElsewhere() },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
            )
        }
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    // Dragging shows the page it would go to; it jumps there on release.
                    var dragging by remember { mutableStateOf<Float?>(null) }
                    val shown = dragging?.roundToInt() ?: page
                    Text("Page ${shown + 1} of $pageCount", style = MaterialTheme.typography.bodySmall)
                    if (pageCount > 1) {
                        // Right-to-left books run the slider the same way as their pages.
                        val position = (dragging ?: page.toFloat()).let { if (rtl) (pageCount - 1) - it else it }
                        Slider(
                            value = position,
                            onValueChange = { v -> dragging = if (rtl) (pageCount - 1) - v else v },
                            onValueChangeFinished = { dragging?.let { onSeek(it.roundToInt()) }; dragging = null },
                            valueRange = 0f..(pageCount - 1).toFloat(),
                        )
                    }
                }
            }
        }
    }
}
