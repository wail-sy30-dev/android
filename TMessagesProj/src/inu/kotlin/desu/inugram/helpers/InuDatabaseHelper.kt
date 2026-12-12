package desu.inugram.helpers

import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.MessagesStorage

object InuDatabaseHelper {
    @JvmStatic
    fun migrate(messagesStorage: MessagesStorage) {
        EntinyDatabase.sync(messagesStorage)
    }

    fun loadBookmarks(db: SQLiteDatabase): List<Pair<Long, Int>> {
        val list = ArrayList<Pair<Long, Int>>()
        val cursor = db.queryFinalized("SELECT dialog_id, msg_id FROM inu_bookmarks ORDER BY added_at, msg_id")
        try {
            while (cursor.next()) list.add(cursor.longValue(0) to cursor.intValue(1))
        } finally {
            cursor.dispose()
        }
        return list
    }

    fun addBookmarks(db: SQLiteDatabase, dialogId: Long, msgIds: List<Int>) {
        val now = (System.currentTimeMillis() / 1000).toInt()
        for (id in msgIds) db.exec("INSERT OR IGNORE INTO inu_bookmarks(dialog_id, msg_id, added_at) VALUES(?, ?, ?)", dialogId, id, now)
    }

    fun removeBookmarks(db: SQLiteDatabase, dialogId: Long, msgIds: List<Int>) {
        db.exec("DELETE FROM inu_bookmarks WHERE dialog_id = $dialogId AND msg_id IN (${msgIds.joinToString(",")})")
    }

    fun clearBookmarks(db: SQLiteDatabase) {
        db.exec("DELETE FROM inu_bookmarks")
    }

    fun saveReadTime(db: SQLiteDatabase, dialogId: Long, maxId: Int, readAt: Int) {
        db.exec("INSERT OR REPLACE INTO inu_read_times(dialog_id, max_id, read_at) VALUES(?, ?, ?)", dialogId, maxId, readAt)
    }

    fun deleteReadTime(db: SQLiteDatabase, dialogId: Long, maxId: Int) {
        db.exec("DELETE FROM inu_read_times WHERE dialog_id = ? AND max_id = ?", dialogId, maxId)
    }

    fun loadReadTimesForDialog(db: SQLiteDatabase, dialogId: Long): List<Pair<Int, Int>> {
        val list = ArrayList<Pair<Int, Int>>()
        val cursor = db.queryFinalized("SELECT max_id, read_at FROM inu_read_times WHERE dialog_id = ? ORDER BY max_id", dialogId)
        try {
            while (cursor.next()) list.add(cursor.intValue(0) to cursor.intValue(1))
        } finally {
            cursor.dispose()
        }
        return list
    }

    fun saveContactChange(db: SQLiteDatabase, userId: Long, field: String, oldValue: String?, newValue: String?, date: Int) {
        db.exec("INSERT INTO inu_contact_changes(user_id, field, old_value, new_value, date) VALUES(?, ?, ?, ?, ?)", userId, field, oldValue, newValue, date)
    }

    fun loadContactChanges(db: SQLiteDatabase, userId: Long, limit: Int = 200): List<ContactChangeRow> {
        val list = ArrayList<ContactChangeRow>()
        val cursor = db.queryFinalized(
            "SELECT field, old_value, new_value, date FROM inu_contact_changes WHERE user_id = ? ORDER BY date DESC LIMIT ?",
            userId, limit,
        )
        try {
            while (cursor.next()) {
                list.add(ContactChangeRow(cursor.stringValue(0), cursor.stringValue(1), cursor.stringValue(2), cursor.intValue(3)))
            }
        } finally {
            cursor.dispose()
        }
        return list
    }

    data class ContactChangeRow(val field: String, val oldValue: String?, val newValue: String?, val date: Int)

    fun saveLocalFolderChat(db: SQLiteDatabase, filterId: Int, dialogId: Long) {
        db.exec("INSERT OR IGNORE INTO inu_local_folder_chats(filter_id, dialog_id) VALUES(?, ?)", filterId, dialogId)
    }

    fun removeLocalFolderChat(db: SQLiteDatabase, filterId: Int, dialogId: Long) {
        db.exec("DELETE FROM inu_local_folder_chats WHERE filter_id = ? AND dialog_id = ?", filterId, dialogId)
    }

    fun loadLocalFolderChats(db: SQLiteDatabase): Map<Int, Set<Long>> {
        val map = HashMap<Int, HashSet<Long>>()
        val cursor = db.queryFinalized("SELECT filter_id, dialog_id FROM inu_local_folder_chats")
        try {
            while (cursor.next()) {
                map.getOrPut(cursor.intValue(0)) { HashSet() }.add(cursor.longValue(1))
            }
        } finally {
            cursor.dispose()
        }
        return map
    }

    fun saveWatch(db: SQLiteDatabase, userId: Long) {
        db.exec("INSERT OR IGNORE INTO inu_presence_watch(user_id) VALUES(?)", userId)
    }

    fun removeWatch(db: SQLiteDatabase, userId: Long) {
        db.exec("DELETE FROM inu_presence_watch WHERE user_id = ?", userId)
    }

    fun loadWatchedUsers(db: SQLiteDatabase): Set<Long> {
        val set = HashSet<Long>()
        val cursor = db.queryFinalized("SELECT user_id FROM inu_presence_watch")
        try {
            while (cursor.next()) set.add(cursor.longValue(0))
        } finally {
            cursor.dispose()
        }
        return set
    }

    fun appendPresenceLog(db: SQLiteDatabase, userId: Long, statusType: String, timestamp: Int) {
        db.exec("INSERT INTO inu_presence_logs(user_id, status_type, timestamp) VALUES(?, ?, ?)", userId, statusType, timestamp)
    }

    fun loadPresenceLogs(db: SQLiteDatabase, userId: Long, limit: Int = 200): List<Triple<Long, String, Int>> {
        val list = ArrayList<Triple<Long, String, Int>>()
        val cursor = db.queryFinalized("SELECT user_id, status_type, timestamp FROM inu_presence_logs WHERE user_id = ? ORDER BY timestamp DESC LIMIT ?", userId, limit)
        try {
            while (cursor.next()) {
                list.add(Triple(cursor.longValue(0), cursor.stringValue(1), cursor.intValue(2)))
            }
        } finally {
            cursor.dispose()
        }
        return list
    }

    fun getPresenceLogsStatsByUser(db: SQLiteDatabase): List<DialogCacheStat> {
        val list = ArrayList<DialogCacheStat>()
        val cursor = db.queryFinalized("SELECT user_id, COUNT(*), SUM(LENGTH(status_type)) FROM inu_presence_logs GROUP BY user_id")
        try {
            while (cursor.next()) {
                val userId = cursor.longValue(0)
                val count = cursor.intValue(1)
                val textLen = cursor.longValue(2)
                list.add(DialogCacheStat(userId, count, count * 24L + textLen))
            }
        } finally {
            cursor.dispose()
        }
        return list.sortedByDescending { it.estimatedSize }
    }

    fun clearPresenceLogs(db: SQLiteDatabase, userIds: Collection<Long>? = null) {
        if (userIds == null) {
            db.exec("DELETE FROM inu_presence_logs")
        } else if (userIds.isNotEmpty()) {
            db.exec("DELETE FROM inu_presence_logs WHERE user_id IN (${userIds.joinToString(",")})")
        }
    }

    fun prunePresenceLogs(db: SQLiteDatabase, cutoffUnixSec: Long) {
        db.exec("DELETE FROM inu_presence_logs WHERE timestamp < ?", cutoffUnixSec)
    }

    fun getTableStat(db: SQLiteDatabase, table: String, textColumn: String?, rowBytes: Long): DialogCacheStat {
        val sum = if (textColumn != null) "SUM(LENGTH($textColumn))" else "0"
        val cursor = db.queryFinalized("SELECT COUNT(*), $sum FROM $table")
        try {
            if (cursor.next()) {
                val count = cursor.intValue(0)
                return DialogCacheStat(0L, count, count * rowBytes + cursor.longValue(1))
            }
        } finally {
            cursor.dispose()
        }
        return DialogCacheStat(0L, 0, 0L)
    }

    fun saveLocalPin(db: SQLiteDatabase, scope: Int, dialogId: Long, order: Int) {
        db.exec("REPLACE INTO inu_local_pins(scope, dialog_id, pin_order) VALUES(?, ?, ?)", scope, dialogId, order)
    }

    fun removeLocalPin(db: SQLiteDatabase, scope: Int, dialogId: Long) {
        db.exec("DELETE FROM inu_local_pins WHERE scope = ? AND dialog_id = ?", scope, dialogId)
    }

    fun saveHiddenDialog(db: SQLiteDatabase, dialogId: Long) {
        db.exec("REPLACE INTO inu_hidden_dialogs(dialog_id) VALUES(?)", dialogId)
    }

    fun removeHiddenDialog(db: SQLiteDatabase, dialogId: Long) {
        db.exec("DELETE FROM inu_hidden_dialogs WHERE dialog_id = ?", dialogId)
    }

    fun loadHiddenDialogs(db: SQLiteDatabase): Set<Long> {
        val set = HashSet<Long>()
        val cursor = db.queryFinalized("SELECT dialog_id FROM inu_hidden_dialogs")
        try {
            while (cursor.next()) set.add(cursor.longValue(0))
        } finally {
            cursor.dispose()
        }
        return set
    }

    fun loadLocalPins(db: SQLiteDatabase): Map<Int, LinkedHashMap<Long, Int>> {
        val map = HashMap<Int, LinkedHashMap<Long, Int>>()
        val cursor = db.queryFinalized("SELECT scope, dialog_id, pin_order FROM inu_local_pins ORDER BY pin_order ASC")
        try {
            while (cursor.next()) {
                map.getOrPut(cursor.intValue(0)) { LinkedHashMap() }[cursor.longValue(1)] = cursor.intValue(2)
            }
        } finally {
            cursor.dispose()
        }
        return map
    }

    fun saveRecentDialog(db: SQLiteDatabase, dialogId: Long, openedAt: Long) {
        db.exec("REPLACE INTO inu_recent_dialogs(dialog_id, opened_at) VALUES(?, ?)", dialogId, openedAt)
    }

    fun trimRecentDialogs(db: SQLiteDatabase, keep: Int) {
        db.exec(
            "DELETE FROM inu_recent_dialogs WHERE dialog_id NOT IN " +
                "(SELECT dialog_id FROM inu_recent_dialogs ORDER BY opened_at DESC LIMIT ?)",
            keep,
        )
    }

    fun deleteRecentDialog(db: SQLiteDatabase, dialogId: Long) {
        db.exec("DELETE FROM inu_recent_dialogs WHERE dialog_id = ?", dialogId)
    }

    fun clearRecentDialogs(db: SQLiteDatabase) {
        db.exec("DELETE FROM inu_recent_dialogs")
    }

    fun loadRecentDialogs(db: SQLiteDatabase): List<Long> {
        val list = ArrayList<Long>()
        val cursor = db.queryFinalized("SELECT dialog_id FROM inu_recent_dialogs ORDER BY opened_at DESC")
        try {
            while (cursor.next()) {
                list.add(cursor.longValue(0))
            }
        } finally {
            cursor.dispose()
        }
        return list
    }

    data class DialogCacheStat(
        val dialogId: Long,
        val count: Int,
        val estimatedSize: Long,
        val mediaSize: Long = 0L,
        val lastDate: Long = 0L,
        val preview: String = "",
        val latestFromId: Long = 0L,
    )

    fun readKv(db: SQLiteDatabase, key: String): String? {
        val cursor = db.queryFinalized("select value from inu_kv where key = ?", key);
        try {
            if (!cursor.next()) {
                return null;
            }
            return cursor.stringValue(0);
        } finally {
            cursor.dispose();
        }
    }

    fun readKvByPrefix(db: SQLiteDatabase, prefix: String): Map<String, String> {
        val map = HashMap<String, String>()
        val cursor = db.queryFinalized("select key, value from inu_kv where key like ?", "$prefix%")
        try {
            while (cursor.next()) {
                map[cursor.stringValue(0)] = cursor.stringValue(1)
            }
        } finally {
            cursor.dispose()
        }
        return map
    }

    fun writeKv(db: SQLiteDatabase, key: String, value: String) {
        db.exec("INSERT OR REPLACE INTO inu_kv(key, value) VALUES(?, ?)", key, value)
    }
}
