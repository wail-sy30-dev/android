package desu.inugram.helpers.privatenet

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
