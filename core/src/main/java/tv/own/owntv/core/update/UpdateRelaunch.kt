package tv.own.owntv.core.update

import android.content.Context

/**
 * glcn: an update started from inside the app opens the app again once it is installed. The system closes the app
 * to replace it and, on Fire TV and most TV boxes, leaves the person on the launcher, as if the update had failed.
 * The mark is set just before the install is handed over and read once by the "app was replaced" broadcast; an
 * update from anywhere else (Downloader, a store) finds no mark and opens nothing.
 */
object UpdateRelaunch {
    private const val PREFS = "glcn_update_relaunch"
    private const val AT = "at"
    private const val MAX_AGE_MS = 15 * 60_000L

    fun mark(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(AT, System.currentTimeMillis()).commit()
        }
    }

    /** True once when the app was just updated from inside itself; clears the mark either way. */
    fun take(context: Context): Boolean = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong(AT, 0L)
        prefs.edit().remove(AT).commit()
        at > 0L && System.currentTimeMillis() - at in 0..MAX_AGE_MS
    }.getOrDefault(false)
}
