package de.freal.toleo.stats

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock

/** Logs when Toleo comes to the foreground and leaves it. */
class AppVisits : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private var since = 0L

    /** An activity is being recreated (rotation, theme switch), so the app isn't really leaving. */
    private var recreating = false

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0 && !recreating) {
            since = SystemClock.elapsedRealtime()
            ActivityLog.log(EventType.APP_OPENED)
        }
        recreating = false
    }

    override fun onActivityStopped(activity: Activity) {
        if (--started > 0) return
        recreating = activity.isChangingConfigurations
        if (!recreating) {
            val visit = SystemClock.elapsedRealtime() - since
            ActivityLog.add(newEvent(EventType.APP_CLOSED, System.currentTimeMillis(), null, durationMs = visit))
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
