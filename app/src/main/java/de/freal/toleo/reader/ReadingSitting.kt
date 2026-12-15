package de.freal.toleo.reader

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One sitting in a reader: the time it stays in the foreground without a break. Leaving the reader,
 * switching apps or turning the screen off ends the sitting; a rotation or theme switch doesn't.
 * Kept in the reader's ViewModel so it survives the activity being recreated.
 */
class ReadingSitting {
    /** [SystemClock.elapsedRealtime] when the sitting began; 0 while none is running. */
    private var startedAt = 0L
    private var counted = false

    fun start() {
        if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()
    }

    fun end() {
        startedAt = 0L
        counted = false
    }

    fun remainingMs(): Long = (LENGTH_MS - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0L)

    /** True the first time it's called once the sitting is long enough. */
    fun claim(): Boolean {
        if (counted || startedAt == 0L || remainingMs() > 0) return false
        counted = true
        return true
    }

    companion object {
        /** A sitting this long puts the book on the "Also reading" shelf. */
        const val LENGTH_MS = 5 * 60 * 1000L
    }
}

/** Times [sitting] while this activity is started, and calls [onLongEnough] once it reaches [ReadingSitting.LENGTH_MS]. */
fun ComponentActivity.trackSitting(sitting: ReadingSitting, onLongEnough: suspend () -> Unit) {
    lifecycle.addObserver(
        LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !isChangingConfigurations) sitting.end()
        },
    )
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            sitting.start()
            delay(sitting.remainingMs())
            if (sitting.claim()) withContext(NonCancellable) { onLongEnough() }
        }
    }
}
