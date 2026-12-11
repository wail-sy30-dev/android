package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject

/** Transport boundary used by the no-network synthetic Android smoke test. */
internal interface HostedBotPilotTransport {
    val slot: Int
    fun active(): Boolean
    fun send(type: String, params: Map<String, Any?>, cb: (JsonObject) -> Unit)
}

/** Debug-only controller. Must not be exposed from production settings. Main thread only. */
internal class HostedBotPilotController(private val transport: HostedBotPilotTransport, private val peerId: Long, private val bot: Long) {
    private val state = HostedBotConsent(transport.slot, bot)
    private val stopKey = "hosted_fixture_pending_stop_${transport.slot}_${peerId}_$bot"
    private val params = mapOf("bot" to bot, "chat_kind" to "direct")
    private var valid = true
    private var inFlight = false
    private var issued: String? = null
    private fun active() = valid && transport.active()
    private fun pendingStop() = PnClient.prefs.getBoolean(stopKey, false)
    private fun ok(response: JsonObject) = response.get("ok")?.asBoolean == true
    private fun req(type: String, extras: Map<String, Any?> = emptyMap(), cb: (JsonObject) -> Unit) {
        transport.send("hosted.$type", params + extras) { if (active()) cb(it) }
    }
    fun close() { valid = false; issued = null }
    fun takeIssuedFixtureToken(): String? {
        if (!active()) { issued = null; return null }
        return issued.also { issued = null }
    }
    fun ownerCreate(username: String, done: (Boolean) -> Unit) {
        if (!active() || inFlight || username.isBlank()) return
        inFlight = true
        req("owner.create", mapOf("username" to username.trim())) { r -> inFlight = false; done(ok(r)) }
    }
    fun ownerList(done: (JsonObject) -> Unit) {
        if (active()) req("owner.list", cb = done)
    }
    fun inbox(done: (JsonObject) -> Unit) {
        val scope = state.composeScope() ?: return
        if (!active() || pendingStop()) return
        req("inbox") { if (!pendingStop() && state.acceptReply(scope)) done(it) }
    }
    fun ownerRotate(done: (Boolean) -> Unit) {
        if (!active() || inFlight) return
        issued = null
        inFlight = true
        req("owner.rotate") { r ->
            inFlight = false
            issued = if (ok(r)) r.get("issued_fixture_token")?.asString else null
            done(issued != null)
        }
    }
    fun ownerRevoke(done: (Boolean) -> Unit) {
        if (!active() || inFlight) return
        issued = null
        inFlight = true
        req("owner.revoke") { r -> inFlight = false; done(ok(r)) }
    }
    fun refresh(arabic: Boolean, done: (HostedBotConsent.Phase, String?) -> Unit) {
        val scope = state.checkConnection(active())
        if (!active() || inFlight) { done(state.phase, null); return }
        if (pendingStop()) { flushStop { done(state.phase, null) }; return }
        req("info") { r ->
            val d = if (ok(r)) r.getAsJsonObject("consent") else null
            val text = d?.get(if (arabic) "ar" else "en")?.asString
            val version = d?.get("version")?.asInt
            state.applyInfo(scope, if (text != null && version != null) HostedBotConsent.Disclosure(version, text) else null,
                r.get("started")?.asBoolean == true)
            done(state.phase, state.disclosure?.text)
        }
    }
    fun start(done: (Boolean) -> Unit) {
        if (!active() || inFlight || pendingStop()) return
        val (scope, version) = state.beginStart() ?: return
        inFlight = true
        req("start", mapOf("consent_version" to version)) { r ->
            inFlight = false
            state.finishStart(scope, ok(r))
            if (pendingStop()) flushStop { done(false) } else done(state.canCompose)
        }
    }
    fun stop(done: (Boolean) -> Unit) {
        state.beginStop()
        if (!PnClient.prefs.edit().putBoolean(stopKey, true).commit()) { done(false); return }
        flushStop(done)
    }
    private fun flushStop(done: (Boolean) -> Unit) {
        if (!active() || inFlight) { done(false); return }
        inFlight = true
        req("stop") { r ->
            inFlight = false
            val cleared = ok(r) && PnClient.prefs.edit().remove(stopKey).commit()
            if (cleared) state.resetAfterConfirmedStop() else state.checkConnection(false)
            done(cleared)
        }
    }
    fun send(text: String, nonce: String, done: (Boolean) -> Unit) {
        val scope = state.composeScope() ?: return
        if (!active() || pendingStop() || text.isBlank() || text.length > 500) return
        req("send", mapOf("text" to text, "nonce" to nonce)) { r ->
            if (!pendingStop() && state.acceptReply(scope)) done(ok(r))
        }
    }
}
