package desu.inugram.helpers.privatenet

import com.google.gson.JsonObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** Saved contacts: people the user keeps under their own display name (stock Contacts screen, rename, delete). */
object PnContacts {
    private class Entry(val first: String, val last: String)

    private val map = java.util.concurrent.ConcurrentHashMap<Long, Entry>()

    fun isContact(serverId: Long) = map.containsKey(serverId)

    /** Display name chosen by the user for this contact, or null. */
    fun first(serverId: Long): String? = map[serverId]?.first?.takeIf { it.isNotEmpty() }
    fun last(serverId: Long): String = map[serverId]?.last ?: ""

    private fun userOf(sid: Long): TLRPC.User = PnBridge.makeUser(sid, PnStore.userTitle(sid), PnStore.userUsername(sid), "")

    private fun load(res: JsonObject) {
        res.getAsJsonArray("users")?.forEach { PnClient.parseUser(it.asJsonObject)?.let { u -> PnStore.saveUser(u) } }
        map.clear()
        res.getAsJsonArray("contacts")?.forEach {
            val o = it.asJsonObject
            map[o.get("id").asLong] = Entry(o.get("first")?.takeIf { x -> !x.isJsonNull }?.asString ?: "", o.get("last")?.takeIf { x -> !x.isJsonNull }?.asString ?: "")
        }
    }

    private fun updates(vararg sids: Long): TLRPC.TL_updates {
        val u = TLRPC.TL_updates()
        for (s in sids) u.users.add(userOf(s))
        u.date = (System.currentTimeMillis() / 1000).toInt()
        u.seq = 0
        return u
    }

    private fun sidOf(i: TLRPC.InputUser?): Long? = (i as? TLRPC.TL_inputUser)?.user_id?.minus(PnVirtualAccount.ID_BASE)?.takeIf { it > 0 }

    private fun repaint(vararg sids: Long) {
        AndroidUtilities.runOnUIThread {
            try {
                val slot = PnVirtualAccount.virtualSlot()
                val mc = org.telegram.messenger.MessagesController.getInstance(slot)
                val list = ArrayList<TLRPC.User>()
                for (s in sids) list.add(userOf(s))
                mc.putUsers(list, false)
                org.telegram.messenger.NotificationCenter.getInstance(slot).postNotificationName(org.telegram.messenger.NotificationCenter.updateInterfaces, org.telegram.messenger.MessagesController.UPDATE_MASK_NAME)
            } catch (_: Throwable) {
            }
        }
    }

    /** Loads the saved contacts so their names show up everywhere before the Contacts screen is opened. */
    fun refresh() {
        PnClient.requestWhenReady("contacts.list", emptyMap()) { res ->
            if (PnClient.ok(res)) {
                load(res)
                repaint(*map.keys.toLongArray())
            }
        }
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        when (req) {
            is TLRPC.TL_contacts_getContacts -> {
                PnClient.requestWhenReady("contacts.list", emptyMap()) { res ->
                    if (PnClient.ok(res)) {
                        load(res)
                        val r = TLRPC.TL_contacts_contacts()
                        for (id in map.keys) {
                            r.contacts.add(TLRPC.TL_contact().also { c -> c.user_id = PnBridge.userPeerId(id); c.mutual = false })
                            r.users.add(userOf(id))
                        }
                        PnApi.reply(onComplete, ts, r, null)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_contacts_addContact -> {
                val sid = sidOf(req.id) ?: return false
                val p = mapOf("user" to sid, "first" to (req.first_name ?: ""), "last" to (req.last_name ?: ""))
                PnClient.requestWhenReady("contacts.add", p) { res ->
                    if (PnClient.ok(res)) {
                        map[sid] = Entry(req.first_name ?: "", req.last_name ?: "")
                        PnApi.reply(onComplete, ts, updates(sid), null)
                        repaint(sid)
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_contacts_deleteContacts -> {
                val ids = req.id.mapNotNull { sidOf(it) }
                if (ids.isEmpty()) return false
                PnClient.requestWhenReady("contacts.delete", mapOf("ids" to ids)) { res ->
                    if (PnClient.ok(res)) {
                        ids.forEach { map.remove(it) }
                        PnApi.reply(onComplete, ts, updates(*ids.toLongArray()), null)
                        repaint(*ids.toLongArray())
                    } else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_contacts_importContacts -> {
                val out = TLRPC.TL_contacts_importedContacts()
                val items = req.contacts.toList()
                fun next(k: Int) {
                    if (k >= items.size) {
                        PnApi.reply(onComplete, ts, out, null)
                        return
                    }
                    val c = items[k]
                    val num = (c.phone ?: "").filter { it.isDigit() }
                    if (num.isEmpty()) { next(k + 1); return }
                    PnClient.requestWhenReady("contacts.add", mapOf("number" to num, "first" to (c.first_name ?: ""), "last" to (c.last_name ?: ""))) { res ->
                        if (PnClient.ok(res)) {
                            res.getAsJsonObject("user")?.let { PnClient.parseUser(it)?.let { u -> PnStore.saveUser(u) } }
                            val id = res.getAsJsonObject("contact")?.get("id")?.asLong ?: 0L
                            if (id > 0) {
                                map[id] = Entry(c.first_name ?: "", c.last_name ?: "")
                                out.imported.add(TLRPC.TL_importedContact().also { x -> x.user_id = PnBridge.userPeerId(id); x.client_id = c.client_id })
                                out.users.add(userOf(id))
                            }
                        }
                        next(k + 1)
                    }
                }
                next(0)
                return true
            }
        }
        return false
    }
}
