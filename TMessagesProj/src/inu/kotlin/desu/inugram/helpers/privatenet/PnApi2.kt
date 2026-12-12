package desu.inugram.helpers.privatenet

import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.RequestDelegateTimestamp
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/** Second batch of virtual-account requests: blocking, devices (sessions). */
object PnApi2 {

    private fun userOf(p: TLRPC.InputPeer?): Long? = when (p) {
        is TLRPC.TL_inputPeerUser -> (p.user_id - PnVirtualAccount.ID_BASE).takeIf { it > 0 || it == -1L }
        else -> null
    }

    private fun privacyField(k: TLRPC.InputPrivacyKey?): String? = when (k) {
        is TLRPC.TL_inputPrivacyKeyStatusTimestamp -> "last_seen"
        is TLRPC.TL_inputPrivacyKeyChatInvite -> "who_add"
        else -> null
    }

    private fun callPrivacyResponse(res: com.google.gson.JsonObject): TL_account.privacyRules? {
        val privacy = res.getAsJsonObject("privacy") ?: return null
        val base = privacy.get("who_call")?.asString ?: return null
        if (base != "nobody" && base != "everyone") return null
        val out = TL_account.privacyRules()
        val deny = TLRPC.TL_privacyValueDisallowUsers()
        val allow = TLRPC.TL_privacyValueAllowUsers()
        privacy.getAsJsonArray("call_deny")?.forEach { deny.users.add(PnBridge.userPeerId(it.asLong)) }
        privacy.getAsJsonArray("call_allow")?.forEach { allow.users.add(PnBridge.userPeerId(it.asLong)) }
        if (deny.users.isNotEmpty()) out.rules.add(deny)
        if (allow.users.isNotEmpty()) out.rules.add(allow)
        out.rules.add(if (base == "nobody") TLRPC.TL_privacyValueDisallowAll() else TLRPC.TL_privacyValueAllowAll())
        res.getAsJsonArray("users")?.forEach {
            PnClient.parseUser(it.asJsonObject)?.let { u ->
                val user = PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, "")
                PnAvatar.userPhoto(u.photo)?.let { photo -> user.photo = photo; user.flags = user.flags or 32 }
                out.users.add(user)
            }
        }
        return out
    }

    private fun callPrivacyParams(rules: List<TLRPC.InputPrivacyRule>): Map<String, Any>? {
        var base: String? = null
        val allow = linkedSetOf<Long>()
        val deny = linkedSetOf<Long>()
        for (rule in rules) {
            when (rule) {
                is TLRPC.TL_inputPrivacyValueAllowAll -> { if (base != null) return null; base = "everyone" }
                is TLRPC.TL_inputPrivacyValueDisallowAll -> { if (base != null) return null; base = "nobody" }
                is TLRPC.TL_inputPrivacyValueAllowChatParticipants -> if (rule.chats.isNotEmpty()) return null
                is TLRPC.TL_inputPrivacyValueDisallowChatParticipants -> if (rule.chats.isNotEmpty()) return null
                is TLRPC.TL_inputPrivacyValueAllowUsers -> for (u in rule.users) {
                    val id = u.user_id - PnVirtualAccount.ID_BASE
                    if (id <= 0) return null
                    allow.add(id)
                }
                is TLRPC.TL_inputPrivacyValueDisallowUsers -> for (u in rule.users) {
                    val id = u.user_id - PnVirtualAccount.ID_BASE
                    if (id <= 0) return null
                    deny.add(id)
                }
                else -> return null
            }
        }
        return mapOf("who_call" to (base ?: return null), "call_allow" to allow.toList(), "call_deny" to deny.toList())
    }

    /** The server ended this session (log out from another device, account deleted): sign out locally. */
    fun localLogout() {
        val slot = PnVirtualAccount.virtualSlot()
        if (slot < 0) return
        org.telegram.messenger.AndroidUtilities.runOnUIThread {
            try {
                org.telegram.messenger.MessagesController.getInstance(slot).performLogout(1)
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic
    fun handle(req: TLObject, onComplete: RequestDelegate?, ts: RequestDelegateTimestamp?): Boolean {
        if (PnAvatar.handle(req, onComplete, ts)) return true
        if (PnFolders.handle(req, onComplete, ts)) return true
        if (PnApi3.handle(req, onComplete, ts)) return true
        when (req) {
            is TL_account.getAccountTTL -> {
                PnApi.reply(onComplete, ts, TLRPC.TL_accountDaysTTL().also { it.days = 365 }, null)
                return true
            }
            is TL_account.deleteAccount -> {
                PnStockLogin.askPin(false) { pin ->
                    if (pin == null) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("PASSWORD_HASH_INVALID"))
                    } else {
                        PnClient.requestWhenReady("user.delete", mapOf("pin" to pin)) { res ->
                            if (PnClient.ok(res)) {
                                PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                                PnClient.signOut() // the server already ended every session of the deleted account
                                localLogout()
                            } else {
                                PnApi.reply(onComplete, ts, null, PnApi.error(if (PnClient.errorCode(res) == "wrong_pin") "PASSWORD_HASH_INVALID" else PnApi.tgError(PnClient.errorCode(res))))
                            }
                        }
                    }
                }
                return true
            }
            is TLRPC.TL_contacts_block -> {
                val uid = userOf(req.id) ?: return false
                PnClient.requestWhenReady("user.block", mapOf("user" to uid, "on" to true)) { res ->
                    if (PnClient.ok(res)) { PnCache.patchUserBlocked(uid, true); PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_contacts_unblock -> {
                val uid = userOf(req.id) ?: return false
                PnClient.requestWhenReady("user.block", mapOf("user" to uid, "on" to false)) { res ->
                    if (PnClient.ok(res)) { PnCache.patchUserBlocked(uid, false); PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null) }
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_contacts_getBlocked -> {
                PnClient.requestWhenReady("user.blocked_list") { res ->
                    val out = TLRPC.TL_contacts_blocked()
                    if (PnClient.ok(res)) {
                        res.getAsJsonArray("users")?.forEach {
                            val u = PnClient.parseUser(it.asJsonObject) ?: return@forEach
                            PnStore.saveUser(u)
                            out.users.add(PnBridge.makeUser(u.id, u.name.ifEmpty { PnBridge.anonName(u.id) }, u.username, ""))
                            val pb = TLRPC.TL_peerBlocked()
                            pb.peer_id = TLRPC.TL_peerUser().also { p -> p.user_id = PnBridge.userPeerId(u.id) }
                            pb.date = (System.currentTimeMillis() / 1000).toInt()
                            out.blocked.add(pb)
                        }
                    }
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TL_account.getPrivacy -> {
                if (req.key is TLRPC.TL_inputPrivacyKeyPhoneCall) {
                    PnClient.requestWhenReady("user.privacy_get", mapOf("calls" to true)) { res ->
                        val rules = if (PnClient.ok(res)) callPrivacyResponse(res) else null
                        PnApi.reply(onComplete, ts, rules, if (rules == null) PnApi.error("PRIVACY_RULES_UNAVAILABLE") else null)
                    }
                    return true
                }
                val field = privacyField(req.key)
                PnClient.requestWhenReady("user.privacy_get") { res ->
                    val out = TL_account.privacyRules()
                    var v = "everyone"
                    if (field != null && PnClient.ok(res)) {
                        v = res.getAsJsonObject("privacy")?.get(field)?.asString ?: "everyone"
                    }
                    out.rules.add(if (v == "nobody") TLRPC.TL_privacyValueDisallowAll() else TLRPC.TL_privacyValueAllowAll())
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TL_account.setPrivacy -> {
                if (req.key is TLRPC.TL_inputPrivacyKeyPhoneCall) {
                    val params = callPrivacyParams(req.rules)
                    if (params == null) {
                        PnApi.reply(onComplete, ts, null, PnApi.error("PRIVACY_VALUE_INVALID"))
                        return true
                    }
                    PnClient.requestWhenReady("user.privacy_set", params) { res ->
                        val rules = if (PnClient.ok(res)) callPrivacyResponse(res) else null
                        PnApi.reply(onComplete, ts, rules, if (rules == null) PnApi.error("PRIVACY_RULES_NOT_SAVED") else null)
                    }
                    return true
                }
                val field = privacyField(req.key)
                if (field == null) {
                    PnApi.reply(onComplete, ts, null, PnApi.error("PRIVACY_KEY_INVALID"))
                    return true
                }
                val everyone = req.rules.any { it is TLRPC.TL_inputPrivacyValueAllowAll }
                PnClient.requestWhenReady("user.privacy_set", mapOf(field to if (everyone) "everyone" else "nobody")) { res ->
                    val out = TL_account.privacyRules()
                    if (PnClient.ok(res)) {
                        out.rules.add(if (everyone) TLRPC.TL_privacyValueAllowAll() else TLRPC.TL_privacyValueDisallowAll())
                        PnApi.reply(onComplete, ts, out, null)
                    } else {
                        PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                    }
                }
                return true
            }
            is TL_account.getAuthorizations -> {
                PnClient.requestWhenReady("sessions.list") { res ->
                    val out = TL_account.authorizations()
                    out.authorization_ttl_days = 365
                    if (PnClient.ok(res)) {
                        res.getAsJsonArray("sessions")?.forEach {
                            val o = it.asJsonObject
                            val a = TLRPC.TL_authorization()
                            a.hash = o.get("sid").asLong
                            a.current = o.get("current")?.asBoolean ?: false
                            a.official_app = true
                            val dev = o.get("device")?.asString ?: ""
                            a.device_model = dev
                            a.platform = "Android"
                            a.system_version = ""
                            a.app_name = "AboOthmanGram"
                            a.app_version = ""
                            a.date_created = ((o.get("created")?.asLong ?: 0L) / 1000).toInt()
                            a.date_active = ((o.get("last_active")?.asLong ?: 0L) / 1000).toInt()
                            a.ip = ""
                            a.country = ""
                            a.region = ""
                            if (a.current) a.hash = 0
                            out.authorizations.add(a)
                        }
                    }
                    PnApi.reply(onComplete, ts, out, null)
                }
                return true
            }
            is TL_account.resetAuthorization -> {
                PnClient.requestWhenReady("sessions.terminate", mapOf("sid" to req.hash)) { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
            is TLRPC.TL_auth_resetAuthorizations -> {
                PnClient.requestWhenReady("sessions.terminate_others") { res ->
                    if (PnClient.ok(res)) PnApi.reply(onComplete, ts, TLRPC.TL_boolTrue(), null)
                    else PnApi.reply(onComplete, ts, null, PnApi.error(PnApi.tgError(PnClient.errorCode(res))))
                }
                return true
            }
        }
        return false
    }
}
