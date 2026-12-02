package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/** Third batch: per-chat settings (pin, mute, slow mode, disappearing timer, default rights). */
object PnApi3 {

    private fun ack(res: JsonObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?, ok: () -> Unit = {}, result: TLObject = TLRPC.TL_boolTrue()) {
        if (PnClient.ok(res)) {
            ok()
            PnApi.reply(onComplete, ts, result, null)
        } else {
            PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
        }
    }

    private fun updates(): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        u.date = (System.currentTimeMillis() / 1000).toInt()
        u.seq = 0
        return u
    }

    private fun peerParams(p: PnApi.Peer): MutableMap<String, Any?> =
        if (p.type == "channel") mutableMapOf("channel" to p.id) else mutableMapOf("peer" to p.id)

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_messages_toggleDialogPin -> {
                val peer = PnApi.resolve((req.peer as? TLRPC.TL_inputDialogPeer)?.peer) ?: return false
                val p = peerParams(peer)
                p["pinned"] = req.pinned
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    ack(res, onComplete, ts, {
                        PnStore.saveDsettings(peer.type, peer.id, pinned = req.pinned)
                        PnBridge.sync()
                    })
                }
                return true
            }
            is TL_account.updateNotifySettings -> {
                val peer = PnApi.resolve((req.peer as? TLRPC.TL_inputNotifyPeer)?.peer) ?: return false
                val until = req.settings?.mute_until ?: 0
                val ms = if (until <= 0) 0L else until.toLong() * 1000L
                val p = peerParams(peer)
                p["mute_until"] = ms
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    ack(res, onComplete, ts, {
                        PnStore.saveDsettings(peer.type, peer.id, mute = ms)
                        PnBridge.sync()
                    })
                }
                return true
            }
            is TLRPC.TL_channels_toggleSlowMode -> {
                val sid = (req.channel as? TLRPC.TL_inputChannel)?.let { it.channel_id - PnBridge.CHANNEL_ID_BASE } ?: return false
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to sid, "slow_seconds" to req.seconds)) { res ->
                    ack(res, onComplete, ts, {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(sid)?.role)) }
                        PnBridge.onChannelChanged(sid)
                    }, updates())
                }
                return true
            }
            is TLRPC.TL_messages_setHistoryTTL -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                val p = peerParams(peer)
                p["ttl"] = req.period
                PnClient.requestWhenReady("dialog.settings", p) { res ->
                    ack(res, onComplete, ts, { PnStore.saveDsettings(peer.type, peer.id, ttl = req.period) }, updates())
                }
                return true
            }
            is TLRPC.TL_messages_editChatDefaultBannedRights -> {
                val peer = PnApi.resolve(req.peer) ?: return false
                if (peer.type != "channel") return false
                val r = req.banned_rights
                var bits = 0
                if (r != null) {
                    if (r.send_messages) bits = bits or 1
                    if (r.invite_users) bits = bits or 2
                    if (r.pin_messages) bits = bits or 4
                    if (r.change_info) bits = bits or 8
                }
                PnClient.requestWhenReady("channel.settings", mapOf("channel" to peer.id, "default_banned" to bits)) { res ->
                    ack(res, onComplete, ts, {
                        res.getAsJsonObject("channel")?.let { PnStore.saveChannel(PnClient.parseChannel(it).copy(role = PnStore.getChannel(peer.id)?.role)) }
                        PnBridge.onChannelChanged(peer.id)
                    }, updates())
                }
                return true
            }
        }
        return false
    }
}
