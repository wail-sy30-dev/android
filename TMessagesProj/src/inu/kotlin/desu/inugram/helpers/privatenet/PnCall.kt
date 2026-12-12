package desu.inugram.helpers.privatenet

import android.util.Base64
import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_phone
import org.telegram.tgnet.tl.TL_update

/**
 * Private 1:1 voice calls. The stock call code (DH key exchange, emoji, call screen, ringing) runs unchanged;
 * this object answers its phone.* requests from the server's call.* ops and turns server pushes into the
 * updatePhoneCall objects the stock code expects. Audio runs on PnRelayAudio (1:1 mode, AES-GCM).
 * The server only keeps the opaque DH values and never sees the key.
 */
object PnCall {
    @JvmStatic
    fun specificUsersTitle(): String = PnReels.t("Specific users", "مستخدمون محددون")

    @JvmStatic
    fun selectCallUsersHint(): String = PnReels.t("Select at least one user in Always Allow, or choose Nobody.", "اختر مستخدمًا واحدًا على الأقل في السماح دائمًا، أو اختر لا أحد.")

    // RFC 3526 group 14, a safe prime with g = 2 (passes the stock isGoodPrime check)
    private const val DH_P = "ffffffffffffffffc90fdaa22168c234c4c6628b80dc1cd129024e088a67cc74020bbea63b139b22514a08798e3404ddef9519b3cd3a431b302b0a6df25f14374fe1356d6d51c245e485b576625e7ec6f44c42e9a637ed6b0bff5cb6f406b7edee386bfb5a899fa5ae9f24117c4b1fe649286651ece45b3dc2007cb8a163bf0598da48361c55d39a69163fa8fd24cf5f83655d23dca3ad961c62f356208552bb9ed529077096966d670c354e4abc9804f1746c08ca18217c32905e462e36ce3be39e772c180e86039b2783a2ec07a28fb5c55df06f4c52c9de2bcbf6955817183995497cea956ae515d2261898fa051015728e5a8aacaa68ffffffffffffffff"
    private const val ACCESS = 1L

    private fun b64(b: ByteArray?): String = if (b == null) "" else Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String?): ByteArray = try { Base64.decode(s ?: "", Base64.NO_WRAP) } catch (_: Throwable) { ByteArray(0) }
    private fun hexBytes(h: String): ByteArray { val o = ByteArray(h.length / 2); for (i in o.indices) o[i] = h.substring(2 * i, 2 * i + 2).toInt(16).toByte(); return o }
    private fun now(): Int = (System.currentTimeMillis() / 1000).toInt()
    private fun sid(uid: Long): Long = PnVirtualAccount.ID_BASE + uid
    private fun slot(): Int = PnVirtualAccount.virtualSlot()

    private fun proto(): TL_phone.TL_phoneCallProtocol {
        val p = TL_phone.TL_phoneCallProtocol()
        p.udp_p2p = true; p.udp_reflector = true; p.min_layer = 65; p.max_layer = 92
        p.library_versions.add("9.0.0")
        return p
    }

    private fun fill(c: TL_phone.PhoneCall, id: Long, caller: Long, callee: Long, video: Boolean) {
        c.id = id; c.access_hash = ACCESS; c.date = now(); c.admin_id = sid(caller); c.participant_id = sid(callee)
        c.video = video; c.protocol = proto()
    }

    private fun wrap(c: TL_phone.PhoneCall): TL_phone.TL_phone_phoneCall { val r = TL_phone.TL_phone_phoneCall(); r.phone_call = c; return r }

    private fun fail(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, code: Int, text: String) {
        val e = TLRPC.TL_error(); e.code = code; e.text = text
        PnApi.reply(onComplete, ts, null, e)
    }

    private fun failFor(onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, res: JsonObject) {
        when (PnClient.errorCode(res)) {
            "privacy_restricted", "blocked" -> fail(onComplete, ts, 403, "USER_PRIVACY_RESTRICTED")
            "busy", "already_in_call" -> fail(onComplete, ts, 400, "USER_BUSY")
            "user_not_found" -> fail(onComplete, ts, 400, "USER_ID_INVALID")
            "call_ended" -> fail(onComplete, ts, 400, "CALL_ALREADY_DECLINED")
            "not_found" -> fail(onComplete, ts, 400, "CALL_PEER_INVALID")
            else -> fail(onComplete, ts, 400, "CALL_PROTOCOL_FLAGS_INVALID")
        }
    }

    // my side of the running call, to build the phoneCall objects of replies
    @Volatile private var curId = 0L
    @Volatile private var curCaller = 0L
    @Volatile private var curCallee = 0L
    @Volatile private var curVideo = false

    private fun me(): Long = PnGroupCall.selfId()

    private fun post(c: TL_phone.PhoneCall, user: TLRPC.User? = null) {
        val s = slot(); if (s < 0) return
        val u = TLRPC.TL_updates()
        val up = TL_update.TL_updatePhoneCall(); up.phone_call = c
        u.updates.add(up)
        u.date = now(); u.seq = 0
        AndroidUtilities.runOnUIThread {
            try {
                if (user != null) { val l = ArrayList<TLRPC.User>(); l.add(user); PnBridge.putUsersMerged(s, l) }
                MessagesController.getInstance(s).processUpdates(u, false)
            } catch (_: Throwable) {}
        }
    }

    private fun discardedObj(id: Long, reason: String?, duration: Int, video: Boolean): TL_phone.TL_phoneCallDiscarded {
        val d = TL_phone.TL_phoneCallDiscarded()
        d.id = id; d.video = video; d.duration = duration
        d.reason = when (reason) {
            "busy" -> TLRPC.TL_phoneCallDiscardReasonBusy()
            "timeout", "missed" -> TLRPC.TL_phoneCallDiscardReasonMissed()
            "disconnect", "error" -> TLRPC.TL_phoneCallDiscardReasonDisconnect()
            else -> TLRPC.TL_phoneCallDiscardReasonHangup()
        }
        return d
    }

    /** Server push of a call event. */
    fun onPush(type: String, obj: JsonObject) {
        try { onPush0(type, obj) } catch (_: Throwable) {}
    }

    private fun onPush0(type: String, obj: JsonObject) {
        val id = obj.get("call_id")?.asLong ?: return
        when (type) {
            "call.incoming" -> {
                val from = jobj(obj, "from") ?: return
                val fid = from.get("id")?.asLong ?: return
                val c = TL_phone.phoneCallRequested()
                fill(c, id, fid, me(), obj.get("video")?.asBoolean == true)
                c.g_a_hash = unb64(obj.get("g_a_hash")?.asString)
                val name = from.get("name")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val un = from.get("username")?.takeIf { !it.isJsonNull }?.asString
                curId = id; curCaller = fid; curCallee = me(); curVideo = c.video
                post(c, PnBridge.makeUser(fid, name, un, ""))
            }
            "call.ringing" -> {
                val c = TL_phone.TL_phoneCallWaiting()
                fill(c, id, me(), curCallee, curVideo)
                c.receive_date = now()
                post(c)
            }
            "call.accepted" -> {
                val c = TL_phone.TL_phoneCallAccepted()
                fill(c, id, me(), curCallee, curVideo)
                c.g_b = unb64(obj.get("g_b")?.asString)
                post(c)
            }
            "call.confirmed" -> {
                val c = TL_phone.TL_phoneCall()
                fill(c, id, curCaller, me(), curVideo)
                c.g_a_or_b = unb64(obj.get("g_a")?.asString)
                c.key_fingerprint = obj.get("fp")?.asString?.toLongOrNull() ?: 0L
                c.start_date = now()
                post(c)
            }
            "call.ended" -> {
                val d = discardedObj(id, obj.get("reason")?.asString, 0, curVideo)
                post(d)
                PnRelayAudio.onEnded(id)
            }
        }
    }

    /** After a reconnect: a call that rings for me while the app was offline is shown now (the server keeps it ringing up to 45 s). */
    private fun jobj(o: JsonObject, k: String): JsonObject? = o.get(k)?.takeIf { it.isJsonObject }?.asJsonObject

    fun onResumed(s: PnSession) {
        s.request("call.active", emptyMap()) { res ->
          try {
            if (!PnClient.ok(res)) return@request
            val c = jobj(res, "call") ?: return@request
            if (c.get("state")?.asString != "ringing") return@request
            val from = jobj(res, "from") ?: return@request
            if (c.get("callee")?.asLong != me() || curId == c.get("call_id")?.asLong) return@request
            val o = JsonObject()
            o.addProperty("call_id", c.get("call_id").asLong); o.add("from", from)
            o.addProperty("g_a_hash", c.get("g_a_hash")?.asString ?: ""); o.addProperty("video", c.get("video")?.asBoolean == true)
            onPush("call.incoming", o)
          } catch (_: Throwable) {}
        }
    }

    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_getDhConfig -> {
                val r = TLRPC.TL_messages_dhConfig()
                r.g = 2; r.p = hexBytes(DH_P); r.version = 1
                r.random = ByteArray(256).also { java.security.SecureRandom().nextBytes(it) }
                PnApi.reply(onComplete, ts, r, null)
                return true
            }
            is TL_phone.requestCall -> {
                val uid = (req.user_id as? TLRPC.TL_inputUser)?.user_id?.minus(PnVirtualAccount.ID_BASE) ?: return false
                if (uid <= 0) return false
                PnClient.requestWhenReady("call.request", mapOf("to" to uid, "g_a_hash" to b64(req.g_a_hash), "video" to false)) { res ->
                    if (!PnClient.ok(res)) { failFor(onComplete, ts, res); return@requestWhenReady }
                    val id = res.get("call_id").asLong
                    curId = id; curCaller = me(); curCallee = uid; curVideo = false
                    val c = TL_phone.TL_phoneCallWaiting()
                    fill(c, id, me(), uid, false)
                    PnApi.reply(onComplete, ts, wrap(c), null)
                }
                return true
            }
            is TL_phone.receivedCall -> {
                PnClient.requestWhenReady("call.received", mapOf("call_id" to req.peer.id)) { _ -> PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                return true
            }
            is TL_phone.acceptCall -> {
                PnClient.requestWhenReady("call.accept", mapOf("call_id" to req.peer.id, "g_b" to b64(req.g_b))) { res ->
                    if (!PnClient.ok(res)) {
                        if (PnClient.errorCode(res) == "call_ended") PnApi.reply(onComplete, ts, wrap(discardedObj(req.peer.id, "hangup", 0, curVideo)), null)
                        else failFor(onComplete, ts, res)
                        return@requestWhenReady
                    }
                    val c = TL_phone.TL_phoneCallWaiting()
                    fill(c, req.peer.id, curCaller, me(), curVideo)
                    c.g_a_hash = unb64(res.get("g_a_hash")?.asString)
                    PnApi.reply(onComplete, ts, wrap(c), null)
                }
                return true
            }
            is TL_phone.confirmCall -> {
                PnClient.requestWhenReady("call.confirm", mapOf("call_id" to req.peer.id, "g_a" to b64(req.g_a), "fp" to req.key_fingerprint.toString())) { res ->
                    if (!PnClient.ok(res)) { failFor(onComplete, ts, res); return@requestWhenReady }
                    val c = TL_phone.TL_phoneCall()
                    fill(c, req.peer.id, me(), curCallee, curVideo)
                    c.g_a_or_b = unb64(res.get("g_b")?.asString)
                    c.key_fingerprint = req.key_fingerprint
                    c.start_date = now()
                    PnApi.reply(onComplete, ts, wrap(c), null)
                }
                return true
            }
            is TL_phone.discardCall -> {
                val id = req.peer.id
                val r = when (req.reason) {
                    is TLRPC.TL_phoneCallDiscardReasonBusy -> "busy"
                    is TLRPC.TL_phoneCallDiscardReasonMissed -> "timeout"
                    is TLRPC.TL_phoneCallDiscardReasonDisconnect -> "disconnect"
                    else -> "hangup"
                }
                PnClient.requestWhenReady("call.discard", mapOf("call_id" to id, "reason" to r)) { res ->
                    val dur = if (PnClient.ok(res)) (res.get("duration")?.asInt ?: 0) else 0
                    val u = TLRPC.TL_updates()
                    val up = TL_update.TL_updatePhoneCall(); up.phone_call = discardedObj(id, r, dur, curVideo)
                    u.updates.add(up); u.date = now(); u.seq = 0
                    PnApi.reply(onComplete, ts, u, null)
                }
                return true
            }
            is TL_phone.setCallRating -> {
                val u = TLRPC.TL_updates(); u.date = now(); u.seq = 0
                PnApi.reply(onComplete, ts, u, null); return true
            }
            is TL_phone.saveCallDebug -> { PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null); return true }
        }
        return false
    }
}
