package desu.inugram.helpers.privatenet

import java.util.concurrent.ConcurrentHashMap

/** Latest known view counts of channel posts, filled from every server message and from msg.views answers. */
object PnViews {
    private val counts = ConcurrentHashMap<String, Int>()

    private fun key(channel: Long, id: Long) = "$channel:$id"

    fun put(channel: Long, id: Long, n: Int) {
        if (channel > 0 && n > 0) counts[key(channel, id)] = n
    }

    fun get(channel: Long, id: Long): Int = counts[key(channel, id)] ?: 1
}
