package de.freal.toleo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import de.freal.toleo.library.IncomingFile
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.EventType
import de.freal.toleo.sync.SyncWorker
import de.freal.toleo.ui.account.AccountScreen
import de.freal.toleo.ui.account.AccountViewModel
import de.freal.toleo.ui.library.LibraryScreen
import de.freal.toleo.ui.library.LibraryViewModel
import de.freal.toleo.ui.login.LoginScreen
import de.freal.toleo.ui.theme.ToleoTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = (application as ToleoApp).container
        setContent {
            ToleoTheme { ToleoNav(container) }
        }
        val fromHistory = intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) {
            handleViewIntent(intent)
            handleWidgetIntent(intent)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
        handleWidgetIntent(intent)
    }

    /** A tap on the home screen widget: the library opens that book once it is up. */
    private fun handleWidgetIntent(intent: android.content.Intent?) {
        val id = intent?.getStringExtra(de.freal.toleo.widget.CurrentBookWidget.EXTRA_OPEN_BOOK) ?: return
        ActivityLog.log(EventType.WIDGET_OPENED, id)
        (application as ToleoApp).container.openRequest.value = id
    }

    /**
     * "Open with" or "Share" to Toleo for local EPUB files, such as a DRM-free library loan
     * downloaded from Libby: read locally, never synced. Adobe-protected loans are explained
     * rather than failing with a reader error.
     */
    private fun handleViewIntent(intent: android.content.Intent?) {
        intent ?: return
        val uri = when (intent.action) {
            android.content.Intent.ACTION_VIEW -> intent.data
            android.content.Intent.ACTION_SEND -> androidx.core.content.IntentCompat.getParcelableExtra(
                intent, android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java,
            )
            else -> null
        } ?: return
        val container = (application as ToleoApp).container
        fun toast(text: String) = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
        val name = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment
        if (IncomingFile.kind(name, intent.type ?: contentResolver.getType(uri)) == IncomingFile.Kind.AdobeToken) {
            toast(IncomingFile.ADOBE_TOKEN_MESSAGE)
            return
        }
        lifecycleScope.launch {
            val result = runCatching {
                val book = container.library.importLocal(uri)
                IncomingFile.protectedMessage(book.drm)?.let {
                    // Unreadable here, so it shouldn't sit in the library either.
                    container.library.forgetLocal(book.publicationId)
                    return@launch toast(it)
                }
                container.readerSession = de.freal.toleo.reader.ReaderSession.open(container, book).getOrThrow()
            }
            result.onSuccess { startActivity(de.freal.toleo.reader.ReaderActivity.intent(this@MainActivity)) }
                .onFailure { toast("Cannot open file: ${it.message}") }
        }
    }
}

private object Routes {
    const val LOGIN = "login"
    const val LIBRARY = "library"
    const val ACCOUNT = "account?problem={problem}"
    const val KINDLE_IMPORT = "kindle-import"
    const val STATS = "stats"
    fun account(problem: String? = null) = "account?problem=" + android.net.Uri.encode(problem.orEmpty())
}

@Composable
private fun ToleoNav(container: AppContainer) {
    val nav = rememberNavController()
    val session = container.tokens.session.value
    val start = when {
        session == null -> Routes.LOGIN
        !session.deviceRegistered -> Routes.account("Device not registered")
        else -> Routes.LIBRARY
    }
    DisposableEffect(nav) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            ActivityLog.log(EventType.SCREEN, null, "screen" to destination.route?.substringBefore('?'))
        }
        nav.addOnDestinationChangedListener(listener)
        onDispose { nav.removeOnDestinationChangedListener(listener) }
    }
    NavHost(nav, startDestination = if (start.startsWith("account")) Routes.ACCOUNT else start) {
        composable(Routes.LOGIN) {
            val context = androidx.compose.ui.platform.LocalContext.current
            LoginScreen(
                container = container,
                onLoggedIn = {
                    ActivityLog.log(EventType.SIGNED_IN)
                    SyncWorker.schedulePeriodic(context.applicationContext)
                    nav.navigateClearing(Routes.LIBRARY)
                },
                onDeviceProblem = { reason -> nav.navigateClearing(Routes.account(reason)) },
            )
        }
        composable(Routes.LIBRARY) {
            val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
            val vm = viewModel { LibraryViewModel(container, appContext) }
            LibraryScreen(
                vm = vm,
                onAccount = { nav.navigate(Routes.account()) },
                onNeedsLogin = { nav.navigateClearing(Routes.LOGIN) },
            )
        }
        composable(Routes.ACCOUNT) { entry ->
            val problem = entry.arguments?.getString("problem")?.takeIf { it.isNotBlank() }
                ?: if (start.startsWith("account")) "Device not registered" else null
            val vm = viewModel { AccountViewModel(container) }
            val context = androidx.compose.ui.platform.LocalContext.current
            AccountScreen(
                vm = vm,
                deviceProblem = problem,
                onBack = { if (!nav.popBackStack()) nav.navigateClearing(Routes.LIBRARY) },
                onRegistered = { nav.navigateClearing(Routes.LIBRARY) },
                onKindleImport = { nav.navigate(Routes.KINDLE_IMPORT) },
                onStats = { nav.navigate(Routes.STATS) },
                onLoggedOut = {
                    ActivityLog.log(EventType.SIGNED_OUT)
                    SyncWorker.cancelAll(context.applicationContext)
                    nav.navigateClearing(Routes.LOGIN)
                },
            )
        }
        composable(Routes.KINDLE_IMPORT) {
            val vm = viewModel { de.freal.toleo.ui.kindle.KindleImportViewModel(container) }
            de.freal.toleo.ui.kindle.KindleImportScreen(vm = vm, onBack = { nav.popBackStack() })
        }
        composable(Routes.STATS) {
            val vm = viewModel { de.freal.toleo.ui.stats.StatsViewModel(container) }
            de.freal.toleo.ui.stats.StatsScreen(vm = vm, onBack = { nav.popBackStack() })
        }
    }
}

private fun NavHostController.navigateClearing(route: String) = navigate(route) {
    popUpTo(0) { inclusive = true }
}
