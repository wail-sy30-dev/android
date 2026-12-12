package desu.inugram.helpers.privatenet

/** UI state for a dedicated pilot inbox. Wire this only to the selected signed-in session. */
internal class HostedBotConsent(private val slot: Int, private val bot: Long) {
    enum class Phase { CHECKING, OFFER, STARTING, READY, STOPPING, UNAVAILABLE, STOP_UNCONFIRMED }
    data class Scope(val slot: Int, val bot: Long, val revision: Long)
    data class Disclosure(val version: Int, val text: String)

    private var revision = 0L
    private var connected = false
    var phase = Phase.CHECKING
        private set
    var disclosure: Disclosure? = null
        private set
    val canCompose: Boolean get() = connected && phase == Phase.READY
    private fun currentScope() = Scope(slot, bot, revision)

    fun checkConnection(on: Boolean): Scope {
        connected = on
        revision++
        disclosure = null
        phase = if (phase == Phase.STOPPING || phase == Phase.STOP_UNCONFIRMED) Phase.STOP_UNCONFIRMED else Phase.CHECKING
        return currentScope()
    }

    /** Never lift a sticky unconfirmed Stop by reconnecting. Offer Stop retry instead. */
    fun applyInfo(scope: Scope, info: Disclosure?, started: Boolean) {
        if (scope != currentScope() || !connected || phase != Phase.CHECKING) return
        disclosure = info?.takeIf { it.version > 0 && it.text.isNotBlank() }
        phase = if (disclosure == null) Phase.UNAVAILABLE else if (started) Phase.READY else Phase.OFFER
    }

    fun beginStart(): Pair<Scope, Int>? {
        if (!connected || phase != Phase.OFFER) return null
        val version = disclosure?.version ?: return null
        phase = Phase.STARTING
        revision++
        return currentScope() to version
    }

    fun finishStart(scope: Scope, ok: Boolean) {
        if (scope != currentScope() || !connected || phase != Phase.STARTING) return
        phase = if (ok) Phase.READY else Phase.CHECKING
    }

    /** Caller queues Stop behind any in-flight Start on the same session. */
    fun beginStop(): Scope? {
        if (phase !in setOf(Phase.STARTING, Phase.READY, Phase.STOP_UNCONFIRMED)) return null
        revision++
        phase = if (connected) Phase.STOPPING else Phase.STOP_UNCONFIRMED
        return if (connected) currentScope() else null
    }

    fun finishStop(scope: Scope, ok: Boolean) {
        if (scope != currentScope() || phase != Phase.STOPPING) return
        phase = if (!ok) Phase.STOP_UNCONFIRMED else if (disclosure != null) Phase.OFFER else Phase.CHECKING
    }

    /** Called only after the server confirms Stop and the pending marker is removed. */
    fun resetAfterConfirmedStop() {
        revision++
        disclosure = null
        phase = Phase.CHECKING
    }

    fun composeScope(): Scope? = if (canCompose) currentScope() else null
    fun acceptReply(scope: Scope): Boolean = canCompose && scope == currentScope()
}
