package desu.inugram.helpers.privatenet

/** full38: all four false = edits and deletes apply for everyone (server behavior). Was: "nothing propagates". The server is not changed; these only decide what this app does with it. */
object PnPolicy {
    /** Delete events and sync gaps from the server never remove a message here. */
    const val KEEP_REMOTE_DELETES = false

    /** Edit events from the server never change a message here (the first text seen stays). */
    const val KEEP_REMOTE_EDITS = false

    /** My own delete only hides the message on this device (tombstone). Nothing is sent to the server. */
    const val LOCAL_DELETE_ONLY = false

    /** My own edit is stored only on this device. false = send it to the server as before. */
    const val OWN_EDIT_LOCAL_ONLY = false

    /** Needs a server op "msg.count"; off until the server has it. */
    const val SERVER_COUNT = false

    fun localDelete(peerType: String, peerId: Long, ids: List<Long>) {
        if (ids.isEmpty()) return
        PnStore.tombstone(peerType, peerId, ids)
        PnLive.deleted(peerType, peerId, ids)
    }
}
