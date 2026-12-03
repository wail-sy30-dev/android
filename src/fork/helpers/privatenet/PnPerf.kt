package desu.inugram.helpers.privatenet

import android.os.SystemClock

/** Cold-start timer: app open to first list paint to final list paint. Shown once per process as a toast. */
object PnPerf {
    private val t0 = SystemClock.elapsedRealtime()
    private val marks = LinkedHashMap<String, Long>()
    private var shown = false

    @Synchronized
    fun mark(name: String) {
        if (shown || marks.containsKey(name)) return
        marks[name] = SystemClock.elapsedRealtime() - t0
        if (name == "sync_done") {
            shown = true
            val first = marks["first_paint"] ?: -1L
            val conn = marks["connected"] ?: -1L
            val text = "\u23F1 first list " + first + " ms | connected " + conn + " ms | all synced " + (marks["sync_done"] ?: -1L) + " ms"
            org.telegram.messenger.AndroidUtilities.runOnUIThread {
                try {
                    android.widget.Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                }
            }
        }
    }
}

/** Chats whose recent history was fetched since the socket connected: opening them needs no network wait. */
object PnFresh {
    private val keys = HashSet<String>()

    @Synchronized
    fun mark(type: String, id: Long) { keys.add(PnCtx.slot.toString() + type + id) }

    @Synchronized
    fun isFresh(type: String, id: Long) = keys.contains(PnCtx.slot.toString() + type + id)

    @Synchronized
    fun clear() = keys.clear()
}
