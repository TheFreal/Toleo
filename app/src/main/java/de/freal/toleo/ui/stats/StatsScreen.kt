package de.freal.toleo.ui.stats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.freal.toleo.AppContainer
import de.freal.toleo.stats.ActivityEvent
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.BookStats
import de.freal.toleo.stats.EventType
import de.freal.toleo.stats.MIN_SESSION_MS
import de.freal.toleo.stats.ReadingSession
import de.freal.toleo.stats.ReadingStats
import de.freal.toleo.stats.StatsPeriod
import de.freal.toleo.stats.describe
import de.freal.toleo.stats.formatDuration
import de.freal.toleo.stats.formatPercent
import de.freal.toleo.stats.readingStats
import de.freal.toleo.stats.wpm
import de.freal.toleo.stats.yearsWithReading
import de.freal.toleo.stats.zoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class StatsViewModel(container: AppContainer) : ViewModel() {
    private val dao = ActivityLog.dao
    private val sessions = dao.observeSessions()
    private val finishes = dao.observeEvents(listOf(EventType.FINISHED.name, EventType.UNFINISHED.name))

    val period = MutableStateFlow<StatsPeriod>(StatsPeriod.Last30Days)

    val periods = sessions
        .map { all -> listOf(StatsPeriod.Last30Days) + yearsWithReading(all, ZonedDateTime.now()).map(StatsPeriod::Year) + StatsPeriod.AllTime }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), listOf(StatsPeriod.Last30Days, StatsPeriod.AllTime))

    /** Null until loaded. */
    val stats = combine(sessions, finishes, period) { s, f, p -> readingStats(s, f, p, ZonedDateTime.now()) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Newest first, without quick looks. */
    val history = sessions.map { all -> all.filter { it.activeMs >= MIN_SESSION_MS }.asReversed() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val logLimit = MutableStateFlow(LOG_PAGE)
    val log = logLimit.flatMapLatest { dao.observeNewest(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun mayHaveOlder(shown: List<ActivityEvent>) = shown.size >= logLimit.value

    fun showOlder() { logLimit.value += LOG_PAGE }

    /** Book titles for the log, from the library and, for books no longer there, from their sessions. */
    val titles = combine(sessions, container.library.observeLibrary()) { s, books ->
        s.associate { it.publicationId to it.title } + books.associate { it.publicationId to it.title }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private companion object {
        const val LOG_PAGE = 300
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(vm: StatsViewModel, onBack: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("Reading statistics") },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                )
                PrimaryTabRow(selectedTabIndex = tab) {
                    listOf("Overview", "Sessions", "Activity log").forEachIndexed { i, name ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(name) })
                    }
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding).fillMaxSize()
        when (tab) {
            0 -> Overview(vm, modifier)
            1 -> Sessions(vm, modifier)
            else -> Log(vm, modifier)
        }
    }
}

private val columnWidth = Modifier.widthIn(max = 640.dp).fillMaxWidth()

@Composable
private fun Page(modifier: Modifier, content: LazyListScope.() -> Unit) =
    LazyColumn(modifier, horizontalAlignment = Alignment.CenterHorizontally, content = content)

@Composable
private fun Note(text: String) = Text(
    text,
    modifier = columnWidth.padding(16.dp),
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

// -------------------------------------------------------------------- overview

@Composable
private fun Overview(vm: StatsViewModel, modifier: Modifier) {
    val period by vm.period.collectAsState()
    val periods by vm.periods.collectAsState()
    val loaded by vm.stats.collectAsState()
    val stats = loaded ?: return
    Page(modifier) {
        item {
            Row(columnWidth.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PeriodChips(periods, period) { vm.period.value = it }
            }
        }
        if (stats.sessions == 0) {
            item { Note("No reading in this period yet. Toleo records your reading from the first book you open after this update.") }
            if (stats.booksFinished > 0) item { Tiles(stats) }
            return@Page
        }
        item { Tiles(stats) }
        item {
            Column(columnWidth.padding(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) { Charts(stats) }
        }
        item { Text("Books", style = MaterialTheme.typography.titleMedium, modifier = columnWidth.padding(horizontal = 16.dp)) }
        items(stats.books, key = { it.publicationId }) { BookRow(it) }
        item {
            Note(
                "A page counts as reading time for up to five minutes. Speed is estimated from the text on pages you read " +
                    "through, so it isn't available for PDFs. Books count as finished when you mark them as finished.",
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeriodChips(periods: List<StatsPeriod>, chosen: StatsPeriod, onChoose: (StatsPeriod) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        periods.forEach { p ->
            FilterChip(
                selected = p == chosen,
                onClick = { onChoose(p) },
                label = {
                    Text(
                        when (p) {
                            StatsPeriod.Last30Days -> "30 days"
                            is StatsPeriod.Year -> p.year.toString()
                            StatsPeriod.AllTime -> "All time"
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun Tiles(stats: ReadingStats) {
    val number = NumberFormat.getIntegerInstance()
    val tiles = listOf(
        "Reading time" to formatDuration(stats.activeMs),
        "Books finished" to number.format(stats.booksFinished),
        "Average speed" to (stats.wpm?.let { "$it words/min" } ?: "–"),
        "Words read" to number.format(stats.words),
        "Days read" to number.format(stats.daysRead),
        "Current streak" to days(stats.currentStreak),
        "Longest streak" to days(stats.longestStreak),
        "Longest session" to formatDuration(stats.longestSessionMs),
    )
    Column(columnWidth.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (label, value) ->
                    Card(Modifier.weight(1f)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(value, style = MaterialTheme.typography.titleLarge)
                            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun days(n: Int) = if (n == 1) "1 day" else "$n days"

@Composable
private fun Charts(stats: ReadingStats) {
    BarChart("Reading time", stats.overTime.map { Bar(it.label, it.name, it.activeMs) }, ::formatDuration)
    if (stats.overTime.any { it.wpm != null }) {
        BarChart("Speed", stats.overTime.map { Bar(it.label, it.name, it.wpm?.toLong()) }, { "$it words/min" })
    }
    BarChart(
        "Time of day",
        stats.byHour.mapIndexed { h, ms -> Bar("$h", "%02d:00 to %02d:00".format(h, (h + 1) % 24), ms) },
        ::formatDuration,
    )
    BarChart(
        "Weekday",
        stats.byWeekday.mapIndexed { i, ms ->
            val day = DayOfWeek.of(i + 1)
            Bar(day.getDisplayName(TextStyle.SHORT, Locale.getDefault()), day.getDisplayName(TextStyle.FULL, Locale.getDefault()), ms)
        },
        ::formatDuration,
    )
}

@Composable
private fun BookRow(book: BookStats) {
    ListItem(
        modifier = columnWidth,
        headlineContent = { Text(book.title) },
        supportingContent = {
            Text(
                listOfNotNull(
                    book.authors.ifBlank { null },
                    if (book.sessions == 1) "1 session" else "${book.sessions} sessions",
                    book.wpm?.let { "$it words/min" },
                    if (book.finished) "finished" else book.progress?.let { "at ${formatPercent(it)}" },
                ).joinToString(" · "),
            )
        },
        trailingContent = { Text(formatDuration(book.activeMs), style = MaterialTheme.typography.bodyMedium) },
    )
}

// -------------------------------------------------------------------- sessions and log

private val dayFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
private val timeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val exactTimeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM)

private fun at(time: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochMilli(time).atZone(zone)

@Composable
private fun DayHeading(day: LocalDate) = Text(
    day.format(dayFormat),
    modifier = columnWidth.padding(start = 16.dp, end = 16.dp, top = 16.dp),
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
)

@Composable
private fun Sessions(vm: StatsViewModel, modifier: Modifier) {
    val history by vm.history.collectAsState()
    val byDay = androidx.compose.runtime.remember(history) { history.groupBy { at(it.start, it.zoneId()).toLocalDate() } }
    Page(modifier) {
        if (history.isEmpty()) item { Note("Your reading sessions will be listed here.") }
        byDay.forEach { (day, sessions) ->
            item(key = "day-$day") { DayHeading(day) }
            items(sessions, key = { it.id }) { SessionRow(it) }
        }
    }
}

@Composable
private fun SessionRow(s: ReadingSession) {
    val zone = s.zoneId()
    val from = s.startProgress
    val to = s.endProgress
    ListItem(
        modifier = columnWidth,
        headlineContent = { Text(s.title) },
        supportingContent = {
            Text(
                listOfNotNull(
                    at(s.start, zone).format(timeFormat) + " to " + at(s.end, zone).format(timeFormat),
                    s.wpm()?.let { "$it words/min" },
                    if (from != null && to != null) "${formatPercent(from)} to ${formatPercent(to)}" else null,
                ).joinToString(" · "),
            )
        },
        trailingContent = { Text(formatDuration(s.activeMs), style = MaterialTheme.typography.bodyMedium) },
    )
}

@Composable
private fun Log(vm: StatsViewModel, modifier: Modifier) {
    val log by vm.log.collectAsState()
    val titles by vm.titles.collectAsState()
    val byDay = androidx.compose.runtime.remember(log) { log.groupBy { at(it.time, ZoneId.systemDefault()).toLocalDate() } }
    Page(modifier) {
        item { Note("Everything Toleo recorded, newest first. It stays on this phone unless you save a backup.") }
        byDay.forEach { (day, events) ->
            item(key = "day-$day") { DayHeading(day) }
            items(events, key = { it.id }) { EventRow(it, titles[it.publicationId]) }
        }
        if (vm.mayHaveOlder(log)) item { TextButton(onClick = vm::showOlder) { Text("Show older") } }
    }
}

@Composable
private fun EventRow(event: ActivityEvent, title: String?) {
    Row(columnWidth.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            at(event.time, ZoneId.systemDefault()).format(exactTimeFormat),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(event.describe(title), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}
