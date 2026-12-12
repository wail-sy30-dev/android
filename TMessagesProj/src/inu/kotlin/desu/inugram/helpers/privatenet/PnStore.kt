package desu.inugram.helpers.privatenet

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.telegram.messenger.ApplicationLoader

/**
 * Local store for the aboOthmanGram private network: message history and
 * channel membership, kept on device so chats open instantly and offline
 * history works. The server remains the source of truth; this is a cache
 * that msg.history / channel.history responses and live events feed.
 */
object PnStore {

    private const val DB_VERSION = 17

    /** One database per account slot so accounts never mix. */
    private val dbs = HashMap<Int, SQLiteDatabase>()

    /** Which server user each slot database was last verified for (in memory; the stamp itself lives in the db). */
    private val verified = HashMap<Int, Long>()

    private val db: SQLiteDatabase
        get() {
            val cur = PnCtx.cur
            val slot = cur.slot
            val uid = cur.me?.id ?: 0L
            synchronized(dbs) {
                val d = dbs.getOrPut(slot) {
                    Helper(ApplicationLoader.applicationContext, "aboothmangram_pn_acct_$slot.db").writableDatabase.also {
                        it.execSQL("CREATE TABLE IF NOT EXISTS tomb (peer_type TEXT NOT NULL, peer_id INTEGER NOT NULL, id INTEGER NOT NULL, PRIMARY KEY (peer_type, peer_id, id))")
                        it.execSQL("CREATE TABLE IF NOT EXISTS floors (peer_type TEXT NOT NULL, peer_id INTEGER NOT NULL, floor INTEGER NOT NULL, PRIMARY KEY (peer_type, peer_id))")
                        it.execSQL("CREATE TABLE IF NOT EXISTS chpts (peer_id INTEGER PRIMARY KEY, pts INTEGER NOT NULL DEFAULT 0)")
                    }
                }
                // full53: a slot database belongs to ONE server user. When another user signs in on the slot (logout then login,
                // or a slot reused), the old rows are wiped so chats never show messages the account did not send/receive.
                if (uid != 0L && verified[slot] != uid) {
                    verifyOwner(d, uid)
                    verified[slot] = uid
                }
                return d
            }
        }

    private fun verifyOwner(d: SQLiteDatabase, uid: Long) {
        try {
            d.execSQL("CREATE TABLE IF NOT EXISTS pn_meta (k TEXT PRIMARY KEY, v TEXT)")
            var owner: Long? = null
            d.rawQuery("SELECT v FROM pn_meta WHERE k = 'owner'", null).use { if (it.moveToFirst()) owner = it.getString(0).toLongOrNull() }
            var mixed = false
            if (owner == null) {
                // old database without a stamp: it is clean only when every message marked as mine was sent by this user
                d.rawQuery("SELECT COUNT(*) FROM messages WHERE mine = 1 AND from_id != ?", arrayOf(uid.toString())).use { if (it.moveToFirst() && it.getLong(0) > 0) mixed = true }
            } else if (owner != uid) mixed = true
            if (mixed) {
                val names = ArrayList<String>()
                d.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata', 'pn_meta')", null).use { while (it.moveToNext()) names.add(it.getString(0)) }
                for (n in names) try { d.execSQL("DELETE FROM \"$n\"") } catch (_: Throwable) { }
                try { PnSeq.reset(PnCtx.cur.slot) } catch (_: Throwable) { }
            }
            d.execSQL("INSERT OR REPLACE INTO pn_meta (k, v) VALUES ('owner', ?)", arrayOf(uid.toString()))
        } catch (_: Throwable) { }
    }

    /** Run many writes as one commit (a single disk sync instead of one per row). Re-entrant. */
    @Synchronized
    fun <T> inTx(block: () -> T): T {
        val d = db
        d.beginTransaction()
        try {
            val r = block()
            d.setTransactionSuccessful()
            return r
        } finally {
            d.endTransaction()
        }
    }

    private class Helper(ctx: Context, name: String) : SQLiteOpenHelper(ctx, name, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            try {
                db.enableWriteAheadLogging()
                db.execSQL("PRAGMA synchronous=NORMAL")
            } catch (_: Throwable) {
            }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE messages (
                     id INTEGER NOT NULL,
                     peer_type TEXT NOT NULL,          -- 'user' or 'channel'
                     peer_id INTEGER NOT NULL,         -- other user id, or channel id
                     from_id INTEGER NOT NULL,
                     to_id INTEGER NOT NULL,
                     text TEXT NOT NULL,
                     ts INTEGER NOT NULL,
                     mine INTEGER NOT NULL DEFAULT 0,
                     reply_to INTEGER NOT NULL DEFAULT 0,
                     edited INTEGER NOT NULL DEFAULT 0,
                     pinned INTEGER NOT NULL DEFAULT 0,
                     read INTEGER NOT NULL DEFAULT 1,
                     expire_at INTEGER NOT NULL DEFAULT 0,
                     reactions TEXT NOT NULL DEFAULT '',
                     fwd_name TEXT NOT NULL DEFAULT '',
                     fwd_ts INTEGER NOT NULL DEFAULT 0,
                     media TEXT NOT NULL DEFAULT '',
                     grouped TEXT NOT NULL DEFAULT '',
                     svc TEXT NOT NULL DEFAULT '',
                     ents TEXT NOT NULL DEFAULT '',
                     PRIMARY KEY (peer_type, peer_id, id)
                   )"""
            )
            db.execSQL("CREATE INDEX idx_messages_peer ON messages (peer_type, peer_id, id)")
            db.execSQL("CREATE TABLE dsettings (peer_type TEXT NOT NULL, peer_id INTEGER NOT NULL, mute_until INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0, ttl INTEGER NOT NULL DEFAULT 0, unread INTEGER NOT NULL DEFAULT 0, unread_mark INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (peer_type, peer_id))")
            db.execSQL(
                """CREATE TABLE channels (
                     id INTEGER PRIMARY KEY,
                     title TEXT NOT NULL,
                     username TEXT NOT NULL UNIQUE,
                     role TEXT,
                     about TEXT,
                     kind TEXT,
                     members INTEGER,
                     photo INTEGER NOT NULL DEFAULT 0,
                     default_banned INTEGER NOT NULL DEFAULT 0,
                     slow_seconds INTEGER NOT NULL DEFAULT 0,
                     welcome TEXT NOT NULL DEFAULT '',
                     verified INTEGER NOT NULL DEFAULT 0,
                     cflags INTEGER NOT NULL DEFAULT 0
                   )"""
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS pcache (k TEXT PRIMARY KEY, v TEXT NOT NULL, ts INTEGER NOT NULL)")
            db.execSQL(
                """CREATE TABLE users (
                     id INTEGER PRIMARY KEY,
                     number TEXT NOT NULL,
                     name TEXT NOT NULL,
                     username TEXT,
                     photo INTEGER NOT NULL DEFAULT 0,
                     verified INTEGER NOT NULL DEFAULT 0,
                     deleted INTEGER NOT NULL DEFAULT 0
                   )"""
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            try { db.execSQL("CREATE TABLE IF NOT EXISTS pcache (k TEXT PRIMARY KEY, v TEXT NOT NULL, ts INTEGER NOT NULL)") } catch (_: Throwable) {}
            if (oldVersion < 17) {
                // phone numbers of other people are private: drop every cached one (the server no longer sends them)
                try { db.execSQL("UPDATE users SET number = ''") } catch (_: Throwable) {}
            }
            if (oldVersion in 4..7) {
                try { db.execSQL("ALTER TABLE messages ADD COLUMN fwd_name TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
                try { db.execSQL("ALTER TABLE messages ADD COLUMN fwd_ts INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE channels ADD COLUMN about TEXT")
                db.execSQL("ALTER TABLE channels ADD COLUMN kind TEXT")
            }
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE channels ADD COLUMN members INTEGER")
            }
            if (oldVersion < 5) {
                db.execSQL("CREATE TABLE IF NOT EXISTS dsettings (peer_type TEXT NOT NULL, peer_id INTEGER NOT NULL, mute_until INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0, ttl INTEGER NOT NULL DEFAULT 0, unread INTEGER NOT NULL DEFAULT 0, unread_mark INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (peer_type, peer_id))")
                db.execSQL("ALTER TABLE users ADD COLUMN photo INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN photo INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN default_banned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN slow_seconds INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN welcome TEXT NOT NULL DEFAULT ''")
            }
            if (oldVersion < 7) {
                try { db.execSQL("ALTER TABLE channels ADD COLUMN verified INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 10) {
                try { db.execSQL("ALTER TABLE channels ADD COLUMN cflags INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 9) {
                try { db.execSQL("ALTER TABLE dsettings ADD COLUMN unread_mark INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 6) {
                try { db.execSQL("ALTER TABLE users ADD COLUMN verified INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 4) {
                // message ids of DMs and channels overlap on the server: rebuild with a composite key (history is re-fetched)
                db.execSQL("DROP TABLE IF EXISTS messages")
                db.execSQL(
                    """CREATE TABLE messages (
                         id INTEGER NOT NULL, peer_type TEXT NOT NULL, peer_id INTEGER NOT NULL,
                         from_id INTEGER NOT NULL, to_id INTEGER NOT NULL, text TEXT NOT NULL, ts INTEGER NOT NULL,
                         mine INTEGER NOT NULL DEFAULT 0, reply_to INTEGER NOT NULL DEFAULT 0, edited INTEGER NOT NULL DEFAULT 0,
                         pinned INTEGER NOT NULL DEFAULT 0, read INTEGER NOT NULL DEFAULT 1, expire_at INTEGER NOT NULL DEFAULT 0,
                         reactions TEXT NOT NULL DEFAULT '', PRIMARY KEY (peer_type, peer_id, id))"""
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_peer ON messages (peer_type, peer_id, id)")
                try { db.execSQL("ALTER TABLE messages ADD COLUMN fwd_name TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
                try { db.execSQL("ALTER TABLE messages ADD COLUMN fwd_ts INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 11) {
                // must stay after the rebuild above (a rebuilt table has no media column yet)
                try { db.execSQL("ALTER TABLE messages ADD COLUMN media TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
            }
            if (oldVersion < 12) {
                // album id shared by the messages of one album
                try { db.execSQL("ALTER TABLE messages ADD COLUMN grouped TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
            }
            if (oldVersion < 15) {
                // text formatting (JSON list of entities) kept next to the text
                try { db.execSQL("ALTER TABLE messages ADD COLUMN ents TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
            }
            if (oldVersion < 14) {
                try { db.execSQL("ALTER TABLE users ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0") } catch (_: Throwable) {}
            }
            if (oldVersion < 13) {
                // service-message kind ("create" for channel/group creation); empty for ordinary messages
                try { db.execSQL("ALTER TABLE messages ADD COLUMN svc TEXT NOT NULL DEFAULT ''") } catch (_: Throwable) {}
            }
        }
    }

    data class StoredMessage(
        val id: Long, val peerType: String, val peerId: Long,
        val fromId: Long, val toId: Long, val text: String, val ts: Long, val mine: Boolean,
        val replyTo: Long = 0, val edited: Long = 0, val pinned: Boolean = false, val read: Boolean = true,
        val expireAt: Long = 0, val reactions: String = "",
        val fwdName: String = "", val fwdTs: Long = 0,
        val media: String = "", val grouped: String = "", val svc: String = "", val ents: String = "",
    )

    data class Conversation(
        val peerType: String, val peerId: Long, val lastText: String, val lastTs: Long,
        val title: String, val username: String?,
    )

    // ---- writes ----

    @Synchronized
    fun saveUser(u: PnClient.PnUser) {
        val v = ContentValues()
        if (u.deleted) {
            // a deleted account keeps only its id: no name, number, username or photo
            v.put("id", u.id); v.put("number", ""); v.put("name", ""); v.putNull("username")
            v.put("photo", 0); v.put("verified", 0); v.put("deleted", 1)
            db.insertWithOnConflict("users", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            return
        }
        val old = db.rawQuery("SELECT number, name, username, photo, verified FROM users WHERE id = ?", arrayOf(u.id.toString())).use { c ->
            if (c.moveToFirst()) arrayOf(c.getString(0) ?: "", c.getString(1) ?: "", c.getString(2), c.getLong(3).toString(), c.getLong(4).toString()) else null
        }
        v.put("id", u.id)
        // never overwrite a known name/number with an empty one (that renders as "deleted account")
        // full55: the number gets the same guard as the name - response briefs carry no number and used to wipe it
        v.put("number", if (u.number.isEmpty() && old != null) old[0] else u.number)
        v.put("name", if (u.name.isEmpty() && old != null) old[1] else u.name)
        v.put("username", u.username ?: old?.get(2))
        v.put("photo", if (u.photo == 0L && old != null) old[3]!!.toLong() else u.photo)
        v.put("verified", if (u.verified) 1 else 0)
        db.insertWithOnConflict("users", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun saveChannel(ch: PnClient.PnChannel) {
        val old = getChannel(ch.id)
        val v = ContentValues()
        v.put("id", ch.id)
        // full55: an event payload without a title must not blank the stored one (that flickered the chat name to the id)
        v.put("title", if (ch.title.isEmpty() && old != null) old.title else ch.title)
        v.put("username", ch.username)
        v.put("role", ch.role ?: old?.role)
        v.put("about", if (ch.about.isEmpty() && ch.role == null) old?.about ?: "" else ch.about)
        v.put("kind", if (ch.role == null && old != null && ch.kind == "channel") old.kind else ch.kind)
        v.put("members", if (ch.members > 0) ch.members else (old?.members ?: 0))
        v.put("photo", if (ch.role == null && ch.photo == 0L) (old?.photo ?: 0L) else ch.photo)
        v.put("default_banned", ch.defaultBanned)
        v.put("slow_seconds", ch.slowSeconds)
        v.put("welcome", ch.welcome)
        v.put("cflags", ch.cflags)
        v.put("verified", if (ch.verified || channelVerified(ch.id)) 1 else 0)
        db.insertWithOnConflict("channels", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    /** Generic cache of server-derived info (profiles, channel info): JSON text and the time it was last confirmed by the server. */
    fun cacheGet(k: String): Pair<String, Long>? =
        db.rawQuery("SELECT v, ts FROM pcache WHERE k = ?", arrayOf(k)).use { c -> if (c.moveToFirst()) Pair(c.getString(0), c.getLong(1)) else null }

    fun cachePut(k: String, v: String, ts: Long) {
        val cv = ContentValues()
        cv.put("k", k); cv.put("v", v); cv.put("ts", ts)
        db.insertWithOnConflict("pcache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun cacheStale(k: String) {
        val cv = ContentValues()
        cv.put("ts", 0)
        db.update("pcache", cv, "k = ?", arrayOf(k))
    }

    fun setMembers(id: Long, n: Int) {
        val v = ContentValues()
        v.put("members", n)
        db.update("channels", v, "id = ?", arrayOf(id.toString()))
    }

    fun getChannel(id: Long): PnClient.PnChannel? =
        db.rawQuery("SELECT id, title, username, role, about, kind, members, photo, default_banned, slow_seconds, welcome, cflags FROM channels WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) PnClient.PnChannel(
                c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                c.getString(4) ?: "", c.getString(5) ?: "channel", c.getInt(6), c.getLong(7), c.getInt(8), c.getInt(9), c.getString(10) ?: "", false, c.getInt(11),
            ) else null
        }

    @Synchronized
    fun removeChannel(channelId: Long) {
        db.delete("channels", "id = ?", arrayOf(channelId.toString()))
    }

    /** full40: a deleted/left channel leaves no trace: its messages and chat settings go too, so the chat list cannot rebuild it. */
    @Synchronized
    fun purgeChannelLocal(channelId: Long) {
        val id = channelId.toString()
        try { db.delete("messages", "peer_type = 'channel' AND peer_id = ?", arrayOf(id)) } catch (_: Throwable) {}
        try { db.delete("dsettings", "peer_type = 'channel' AND peer_id = ?", arrayOf(id)) } catch (_: Throwable) {}
        try { db.delete("tomb", "peer_type = 'channel' AND peer_id = ?", arrayOf(id)) } catch (_: Throwable) {}
        try { db.delete("floors", "peer_type = 'channel' AND peer_id = ?", arrayOf(id)) } catch (_: Throwable) {}
        try { db.delete("chpts", "peer_id = ?", arrayOf(id)) } catch (_: Throwable) {}
        db.delete("channels", "id = ?", arrayOf(id))
    }

    @Synchronized
    fun saveMessage(msg: PnClient.PnMessage) {
        val myId = PnClient.me?.id ?: -1
        val peerType: String
        val peerId: Long
        if (msg.channelId != 0L) {
            peerType = "channel"
            peerId = msg.channelId
        } else {
            peerType = "user"
            peerId = if (msg.fromId == myId) msg.toId else msg.fromId
        }
        if (isTomb(peerType, peerId, msg.id)) return
        val v = ContentValues()
        v.put("id", msg.id)
        v.put("peer_type", peerType)
        v.put("peer_id", peerId)
        v.put("from_id", msg.fromId)
        v.put("to_id", msg.toId)
        v.put("text", msg.text)
        v.put("ts", msg.ts)
        v.put("mine", if (msg.fromId == myId) 1 else 0)
        v.put("reply_to", msg.replyTo)
        v.put("edited", msg.edited)
        v.put("pinned", if (msg.pinned) 1 else 0)
        v.put("read", if (msg.read) 1 else 0)
        v.put("expire_at", msg.expireAt)
        v.put("reactions", msg.reactions)
        v.put("fwd_name", msg.fwdName)
        v.put("fwd_ts", msg.fwdTs)
        v.put("media", msg.media)
        v.put("grouped", msg.groupId)
        v.put("svc", msg.svc)
        v.put("ents", msg.ents)
        if (PnPolicy.KEEP_REMOTE_EDITS) {
            db.rawQuery("SELECT text, ents, edited FROM messages WHERE peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), msg.id.toString())).use { c ->
                if (c.moveToFirst() && (c.getString(0) != msg.text || c.getLong(2) != msg.edited)) {
                    v.put("text", c.getString(0))
                    v.put("ents", c.getString(1))
                    v.put("edited", c.getLong(2))
                }
            }
        }
        db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        msg.from?.let { saveUser(it) }
    }

    @Synchronized
    fun setEnts(peerType: String, peerId: Long, id: Long, ents: String) {
        val v = ContentValues()
        v.put("ents", ents)
        db.update("messages", v, "peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString()))
    }

    @Synchronized
    fun tombstone(peerType: String, peerId: Long, ids: List<Long>) {
        for (id in ids) db.execSQL("INSERT OR IGNORE INTO tomb (peer_type, peer_id, id) VALUES (?, ?, ?)", arrayOf<Any>(peerType, peerId, id))
    }

    @Synchronized
    fun isTomb(peerType: String, peerId: Long, id: Long): Boolean =
        db.rawQuery("SELECT 1 FROM tomb WHERE peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString())).use { it.moveToFirst() }

    @Synchronized
    fun storedIds(peerType: String, peerId: Long, maxId: Long): List<Long> {
        val out = ArrayList<Long>()
        db.rawQuery("SELECT id FROM messages WHERE peer_type = ? AND peer_id = ? AND id < ?" + (if (maxId > 0) " AND id <= ?" else ""), (if (maxId > 0) arrayOf(peerType, peerId.toString(), SVC_BASE.toString(), maxId.toString()) else arrayOf(peerType, peerId.toString(), SVC_BASE.toString()))).use { while (it.moveToNext()) out.add(it.getLong(0)) }
        return out
    }

    @Synchronized
    fun editLocal(peerType: String, peerId: Long, id: Long, text: String, ents: String) {
        val v = ContentValues()
        v.put("text", text)
        v.put("ents", ents)
        v.put("edited", System.currentTimeMillis())
        db.update("messages", v, "peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString()))
    }

    @Synchronized
    fun countMessages(peerType: String, peerId: Long): Int =
        db.rawQuery("SELECT COUNT(*) FROM messages WHERE peer_type = ? AND peer_id = ? AND id < ?", arrayOf(peerType, peerId.toString(), SVC_BASE.toString())).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    @Synchronized
    fun rankFromNewest(peerType: String, peerId: Long, id: Long): Int =
        db.rawQuery("SELECT COUNT(*) FROM messages WHERE peer_type = ? AND peer_id = ? AND id >= ? AND id < ?", arrayOf(peerType, peerId.toString(), id.toString(), SVC_BASE.toString())).use { if (it.moveToFirst()) it.getInt(0) else 1 }

    @Synchronized
    fun deleteMessages(peerType: String, peerId: Long, ids: List<Long>) {
        for (id in ids) db.delete("messages", "peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString()))
    }

    @Synchronized
    fun markReadUpTo(peerId: Long, upTo: Long) {
        db.execSQL("UPDATE messages SET read = 1 WHERE peer_type = 'user' AND peer_id = ? AND mine = 1 AND id <= ?", arrayOf<Any>(peerId, upTo))
    }

    fun getMessage(peerType: String, peerId: Long, id: Long): StoredMessage? =
        db.rawQuery("SELECT * FROM messages WHERE peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString())).use {
            if (it.moveToFirst()) readMessage(it) else null
        }

    @Synchronized
    fun setPinned(peerType: String, peerId: Long, id: Long, on: Boolean) {
        db.execSQL("UPDATE messages SET pinned = ? WHERE peer_type = ? AND peer_id = ? AND id = ?", arrayOf<Any>(if (on) 1 else 0, peerType, peerId, id))
    }

    @Synchronized
    fun setAllPinned(peerType: String, peerId: Long, on: Boolean) {
        db.execSQL("UPDATE messages SET pinned = ? WHERE peer_type = ? AND peer_id = ?", arrayOf<Any>(if (on) 1 else 0, peerType, peerId))
    }

    const val SVC_BASE = 2_100_000_000L

    /** Local-only note shown inside a DM (not stored on the server), e.g. "this user has blocked you". */
    fun saveNote(peerId: Long, text: String) {
        val v = ContentValues()
        v.put("id", SVC_BASE + peerId)
        v.put("peer_type", "user")
        v.put("peer_id", peerId)
        v.put("from_id", peerId)
        v.put("to_id", PnClient.me?.id ?: 0L)
        v.put("text", text)
        v.put("ts", System.currentTimeMillis())
        v.put("mine", 0)
        v.put("reply_to", 0)
        v.put("edited", 0)
        v.put("pinned", 0)
        v.put("read", 1)
        v.put("expire_at", 0)
        v.put("reactions", "")
        db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun saveChannelNote(channelId: Long, text: String) {
        val v = ContentValues()
        v.put("id", SVC_BASE + channelId)
        v.put("peer_type", "channel")
        v.put("peer_id", channelId)
        v.put("from_id", 0)
        v.put("to_id", 0)
        v.put("text", text)
        v.put("ts", System.currentTimeMillis())
        v.put("mine", 0)
        v.put("reply_to", 0)
        v.put("edited", 0)
        v.put("pinned", 0)
        v.put("read", 1)
        v.put("expire_at", 0)
        v.put("reactions", "")
        db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun hasNote(peerId: Long): Boolean =
        db.rawQuery("SELECT 1 FROM messages WHERE peer_type = 'user' AND peer_id = ? AND id = ?", arrayOf(peerId.toString(), (SVC_BASE + peerId).toString())).use { it.moveToFirst() }

    fun removeChannelNote(channelId: Long) {
        db.execSQL("DELETE FROM messages WHERE peer_type = 'channel' AND peer_id = ? AND id = ?", arrayOf<Any>(channelId, SVC_BASE + channelId))
    }

    fun removeNote(peerId: Long) {
        db.execSQL("DELETE FROM messages WHERE peer_type = 'user' AND peer_id = ? AND id = ?", arrayOf<Any>(peerId, SVC_BASE + peerId))
    }

    /** Drop local rows the server no longer has inside the window it just returned. */
    @Synchronized
    fun reconcile(peerType: String, peerId: Long, serverIds: Set<Long>, window: Int) {
        if (PnPolicy.KEEP_REMOTE_DELETES) return
        // full38: an empty page never wipes the local copy (a failed or partial reply must not hide messages); clears arrive as msg.cleared events.
        if (serverIds.isEmpty()) return
        val minId = serverIds.min()
        val local = ArrayList<Long>()
        db.rawQuery("SELECT id FROM messages WHERE peer_type = ? AND peer_id = ? AND id >= ?", arrayOf(peerType, peerId.toString(), minId.toString())).use {
            while (it.moveToNext()) local.add(it.getLong(0))
        }
        val gone = ArrayList<Long>()
        for (id in local) if (id !in serverIds && id < SVC_BASE) { deleteMessages(peerType, peerId, listOf(id)); gone.add(id) }
        // full43: the stock chat cache must drop them too, otherwise a member who was offline keeps seeing posts the server already deleted
        if (gone.isNotEmpty()) PnLive.deleted(peerType, peerId, gone)
    }

    /** Find which user conversation holds a DM id (ids are unique across DMs on the server). */
    fun dmPeerOf(id: Long): Long? =
        db.rawQuery("SELECT peer_id FROM messages WHERE peer_type = 'user' AND id = ? LIMIT 1", arrayOf(id.toString())).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }

    data class DSettings(val muteUntil: Long = 0, val pinned: Boolean = false, val ttl: Int = 0, val unread: Int = 0, val unreadMark: Boolean = false, val pinRank: Int = 0)

    fun dsettings(peerType: String, peerId: Long): DSettings =
        db.rawQuery("SELECT mute_until, pinned, ttl, unread, unread_mark FROM dsettings WHERE peer_type = ? AND peer_id = ?", arrayOf(peerType, peerId.toString())).use {
            if (it.moveToFirst()) DSettings(it.getLong(0), it.getInt(1) > 0, it.getInt(2), it.getInt(3), it.getInt(4) == 1, it.getInt(1)) else DSettings()
        }

    fun maxPinRank(): Int = db.rawQuery("SELECT MAX(pinned) FROM dsettings", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    @Synchronized
    fun saveDsettings(peerType: String, peerId: Long, mute: Long? = null, pinned: Boolean? = null, ttl: Int? = null, unread: Int? = null, unreadMark: Boolean? = null, pinRank: Int? = null) {
        val o = dsettings(peerType, peerId)
        val v = ContentValues()
        v.put("peer_type", peerType)
        v.put("peer_id", peerId)
        v.put("mute_until", mute ?: o.muteUntil)
        v.put("pinned", if (pinRank != null) pinRank else if (pinned == null) o.pinRank else if (!pinned) 0 else if (o.pinRank > 0) o.pinRank else (maxPinRank() + 1))
        v.put("ttl", ttl ?: o.ttl)
        v.put("unread", unread ?: o.unread)
        v.put("unread_mark", if (unreadMark ?: o.unreadMark) 1 else 0)
        db.insertWithOnConflict("dsettings", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Highest id of my own messages in a DM that the peer has read (channels: everything is read). */
    fun lastReadOutbox(peerType: String, peerId: Long): Int {
        if (peerType == "channel") return Int.MAX_VALUE / 2
        return db.rawQuery("SELECT MAX(id) FROM messages WHERE peer_type = 'user' AND peer_id = ? AND mine = 1 AND read = 1", arrayOf(peerId.toString())).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) else 0
        }
    }

    // ---- history floor: how far down the stored history is contiguous (0 unknown, >0 an id, -1 fully fetched) ----

    fun historyFloor(peerType: String, peerId: Long): Long =
        db.rawQuery("SELECT floor FROM floors WHERE peer_type = ? AND peer_id = ?", arrayOf(peerType, peerId.toString())).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    @Synchronized
    fun setHistoryFloor(peerType: String, peerId: Long, floor: Long) {
        val v = ContentValues()
        v.put("peer_type", peerType); v.put("peer_id", peerId); v.put("floor", floor)
        db.insertWithOnConflict("floors", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- channel pts: Telegram-style per-channel update counter for difference sync (full60) ----

    fun channelPts(channelId: Long): Long =
        db.rawQuery("SELECT pts FROM chpts WHERE peer_id = ?", arrayOf(channelId.toString())).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    @Synchronized
    fun setChannelPts(channelId: Long, pts: Long) {
        if (pts <= 0) return
        val v = ContentValues()
        v.put("peer_id", channelId); v.put("pts", pts)
        db.insertWithOnConflict("chpts", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Live-event pts: stores it when it continues the known sequence; false means the jump skipped events. */
    @Synchronized
    fun noteLivePts(channelId: Long, pts: Long): Boolean {
        if (pts <= 0) return true
        val cur = channelPts(channelId)
        if (cur == 0L) { setChannelPts(channelId, pts); return true }
        if (pts <= cur) return true
        setChannelPts(channelId, pts)
        return pts == cur + 1
    }

    /** An unanchored newest-page fetch makes the newest block contiguous down to its oldest row; only initializes an unknown floor. */
    fun noteNewestPage(peerType: String, peerId: Long, ids: Collection<Long>) {
        if (ids.isEmpty() || historyFloor(peerType, peerId) != 0L) return
        val m = ids.filter { it < SVC_BASE }.minOrNull() ?: return
        setHistoryFloor(peerType, peerId, m)
    }

    // ---- reads ----

    fun history(peerType: String, peerId: Long, limit: Int = 50, beforeId: Long = 0): List<StoredMessage> {
        val args = mutableListOf(peerType, peerId.toString())
        var where = "peer_type = ? AND peer_id = ?"
        if (beforeId > 0) {
            where += " AND id < ?"
            args.add(beforeId.toString())
        }
        val out = ArrayList<StoredMessage>()
        db.rawQuery(
            "SELECT * FROM messages WHERE $where ORDER BY id DESC LIMIT ?",
            (args + limit.toString()).toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) out.add(readMessage(c))
        }
        return out.reversed()
    }

    fun conversations(): List<Conversation> {
        val out = ArrayList<Conversation>()
        db.rawQuery(
            """SELECT m.peer_type, m.peer_id, m.text, m.ts
               FROM messages m
               INNER JOIN (
                 SELECT peer_type, peer_id, MAX(id) AS max_id FROM messages GROUP BY peer_type, peer_id
               ) last ON last.peer_type = m.peer_type AND last.peer_id = m.peer_id AND last.max_id = m.id
               ORDER BY m.ts DESC""",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val peerType = c.getString(0)
                val peerId = c.getLong(1)
                val (title, username) = when (peerType) {
                    "channel" -> channelTitle(peerId) to channelUsername(peerId)
                    else -> userTitle(peerId) to userUsername(peerId)
                }
                out.add(Conversation(peerType, peerId, c.getString(2), c.getLong(3), title, username))
            }
        }
        return out
    }

    /** A profile may hydrate a name before other user fields arrive. Never copy number or profile metadata here. */
    @Synchronized
    fun saveProfileName(userId: Long, name: String) {
        val v = ContentValues().apply { put("name", name) }
        val userIdArgs = arrayOf(userId.toString())
        if (db.update("users", v, "id = ? AND deleted = 0", userIdArgs) == 0) {
            v.put("id", userId)
            v.put("number", "")
            db.insertWithOnConflict("users", null, v, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun userTitle(userId: Long): String =
        db.rawQuery("SELECT name, number FROM users WHERE id = ?", arrayOf(userId.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0).ifEmpty { PnBridge.anonName(userId) } else PnBridge.anonName(userId)
        }

    fun userDeleted(userId: Long): Boolean =
        db.rawQuery("SELECT deleted FROM users WHERE id = ?", arrayOf(userId.toString())).use { c -> c.moveToFirst() && c.getInt(0) == 1 }

    fun userNumber(userId: Long): String =
        db.rawQuery("SELECT number FROM users WHERE id = ?", arrayOf(userId.toString())).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }

    @Synchronized
    fun setReactions(peerType: String, peerId: Long, id: Long, reactions: String) {
        val v = ContentValues()
        v.put("reactions", reactions)
        db.update("messages", v, "peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString()))
    }

    /** Optimistic local reaction: one reaction per user, same rule as the server. */
    @Synchronized
    fun setMyReaction(peerType: String, peerId: Long, id: Long, emoji: String) {
        val m = getMessage(peerType, peerId, id) ?: return
        val arr = try { com.google.gson.JsonParser.parseString(m.reactions.ifEmpty { "[]" }).asJsonArray } catch (_: Throwable) { com.google.gson.JsonArray() }
        val out = com.google.gson.JsonArray()
        var had = false
        for (e in arr) {
            val o = e.asJsonObject
            if (o.get("paid")?.asBoolean == true) { out.add(o); continue }
            var cnt = o.get("count").asInt
            val mine = o.get("mine")?.asBoolean == true
            if (mine) cnt -= 1
            if (!emoji.isEmpty() && o.get("emoji").asString == emoji) { cnt += 1; had = true; o.addProperty("mine", true) } else o.addProperty("mine", false)
            if (cnt > 0) { o.addProperty("count", cnt); out.add(o) }
        }
        if (!emoji.isEmpty() && !had) {
            val o = com.google.gson.JsonObject()
            o.addProperty("emoji", emoji); o.addProperty("count", 1); o.addProperty("mine", true)
            out.add(o)
        }
        val v = ContentValues()
        v.put("reactions", if (out.size() == 0) "" else out.toString())
        db.update("messages", v, "peer_type = ? AND peer_id = ? AND id = ?", arrayOf(peerType, peerId.toString(), id.toString()))
    }

    fun channelVerified(id: Long): Boolean =
        db.rawQuery("SELECT verified FROM channels WHERE id = ?", arrayOf(id.toString())).use { c -> c.moveToFirst() && c.getLong(0) != 0L }

    fun userVerified(userId: Long): Boolean =
        db.rawQuery("SELECT verified FROM users WHERE id = ?", arrayOf(userId.toString())).use { c -> c.moveToFirst() && c.getLong(0) != 0L }

    fun hasUser(userId: Long): Boolean =
        db.rawQuery("SELECT name, number FROM users WHERE id = ?", arrayOf(userId.toString())).use { c ->
            c.moveToFirst() && (!c.getString(0).isNullOrEmpty() || !c.getString(1).isNullOrEmpty() || userDeleted(userId))
        }

    fun userPhoto(userId: Long): Long =
        db.rawQuery("SELECT photo FROM users WHERE id = ?", arrayOf(userId.toString())).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    fun userUsername(userId: Long): String? =
        db.rawQuery("SELECT username FROM users WHERE id = ?", arrayOf(userId.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    fun channelTitle(channelId: Long): String =
        db.rawQuery("SELECT title FROM channels WHERE id = ?", arrayOf(channelId.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) else "#$channelId"
        }

    fun channelUsername(channelId: Long): String? =
        db.rawQuery("SELECT username FROM channels WHERE id = ?", arrayOf(channelId.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /** Every cached user: (id, number, name, username). Used to prime the stock caches on cold start. */
    fun allUsers(): List<PnClient.PnUser> {
        val out = ArrayList<PnClient.PnUser>()
        db.rawQuery("SELECT id, number, name, username, photo, verified FROM users", null).use { c ->
            while (c.moveToNext()) out.add(PnClient.PnUser(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3), 0, c.getLong(4), c.getInt(5) != 0))
        }
        return out
    }

    fun allChannels(): List<PnClient.PnChannel> {
        val out = ArrayList<PnClient.PnChannel>()
        db.rawQuery("SELECT id, title, username, role, about, kind, members FROM channels", null).use { c ->
            while (c.moveToNext()) out.add(PnClient.PnChannel(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3), c.getString(4) ?: "", c.getString(5) ?: "channel", c.getInt(6)))
        }
        return out
    }

    fun myChannels(): List<PnClient.PnChannel> {
        val out = ArrayList<PnClient.PnChannel>()
        db.rawQuery("SELECT id, title, username, role, about, kind, members FROM channels ORDER BY title", null).use { c ->
            while (c.moveToNext()) {
                out.add(PnClient.PnChannel(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4) ?: "", c.getString(5) ?: "channel", c.getInt(6)))
            }
        }
        return out
    }

    @Synchronized
    fun clearAll() {
        db.execSQL("DELETE FROM messages")
        db.execSQL("DELETE FROM channels")
        db.execSQL("DELETE FROM users")
    }

    private fun readMessage(c: android.database.Cursor) = StoredMessage(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        peerType = c.getString(c.getColumnIndexOrThrow("peer_type")),
        peerId = c.getLong(c.getColumnIndexOrThrow("peer_id")),
        fromId = c.getLong(c.getColumnIndexOrThrow("from_id")),
        toId = c.getLong(c.getColumnIndexOrThrow("to_id")),
        text = c.getString(c.getColumnIndexOrThrow("text")),
        ts = c.getLong(c.getColumnIndexOrThrow("ts")),
        mine = c.getInt(c.getColumnIndexOrThrow("mine")) == 1,
        replyTo = c.getLong(c.getColumnIndexOrThrow("reply_to")),
        edited = c.getLong(c.getColumnIndexOrThrow("edited")),
        pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
        read = c.getInt(c.getColumnIndexOrThrow("read")) == 1,
        expireAt = c.getLong(c.getColumnIndexOrThrow("expire_at")),
        reactions = c.getString(c.getColumnIndexOrThrow("reactions")) ?: "",
        fwdName = c.getString(c.getColumnIndexOrThrow("fwd_name")) ?: "",
        fwdTs = c.getLong(c.getColumnIndexOrThrow("fwd_ts")),
        media = c.getString(c.getColumnIndexOrThrow("media")) ?: "",
        grouped = c.getString(c.getColumnIndexOrThrow("grouped")) ?: "",
        svc = c.getString(c.getColumnIndexOrThrow("svc")) ?: "",
        ents = c.getString(c.getColumnIndexOrThrow("ents")) ?: "",
    )
}
