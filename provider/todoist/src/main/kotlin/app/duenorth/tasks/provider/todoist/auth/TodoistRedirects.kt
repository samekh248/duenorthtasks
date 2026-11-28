package app.duenorth.tasks.provider.todoist.auth

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Carries the browser's redirect back to the sign-in that is waiting for it. When the user comes
 * back to the app without one (they closed the sign-in page), the wait ends with null.
 */
internal object TodoistRedirects {
    private var pending: CompletableDeferred<Uri?>? = null
    private var hostClass: Class<out Activity>? = null

    /** Opens the sign-in page with [launch] from [activity], then waits for the redirect. */
    suspend fun await(activity: Activity, launch: () -> Unit): Uri? = withContext(Dispatchers.Main) {
        pending?.complete(null)
        val result = CompletableDeferred<Uri?>()
        pending = result
        hostClass = activity.javaClass
        val handler = Handler(Looper.getMainLooper())
        var left = false
        val watcher = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(a: Activity) {
                if (a === activity) left = true
            }

            override fun onActivityResumed(a: Activity) {
                // Back in the app with no redirect: the page was closed. The redirect, when there
                // is one, arrives before the app resumes; the delay leaves room for a slow one.
                if (a === activity && left) handler.postDelayed({ result.complete(null) }, CANCEL_GRACE_MS)
            }

            override fun onActivityCreated(a: Activity, state: Bundle?) = Unit

            override fun onActivityStarted(a: Activity) = Unit

            override fun onActivityStopped(a: Activity) = Unit

            override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit

            override fun onActivityDestroyed(a: Activity) = Unit
        }
        activity.application.registerActivityLifecycleCallbacks(watcher)
        try {
            launch()
            result.await()
        } finally {
            activity.application.unregisterActivityLifecycleCallbacks(watcher)
            handler.removeCallbacksAndMessages(null)
            if (pending === result) pending = null
        }
    }

    /** Called by [TodoistRedirectActivity]; returns the Activity to bring back to the front. */
    fun deliver(uri: Uri): Class<out Activity>? {
        pending?.complete(uri)
        return hostClass
    }
}

/**
 * Receives `<redirect scheme>://<host>?code=...&state=...` from the browser, hands it to the waiting
 * sign-in, and returns to the screen that started it, which also closes the sign-in tab.
 */
class TodoistRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val host = intent?.data?.let(TodoistRedirects::deliver)
        if (host != null) {
            startActivity(
                Intent(this, host).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } else {
            packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
        }
        finish()
    }
}

private const val CANCEL_GRACE_MS = 1_500L
