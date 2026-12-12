package desu.inugram.helpers

import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.MessagesStorage

// entiny: bump VERSION after any change; new columns go last, nullable or with a constant default; a changed index takes a new name and the old one goes to REMOVED_INDEXES
object EntinyDatabase {
    private const val VERSION = "32"

    private val TABLES = mapOf(
        "inu_kv" to listOf("key TEXT PRIMARY KEY", "value TEXT"),
        "inu_folder_meta" to listOf("filter_id INTEGER PRIMARY KEY", "emoticon TEXT"),
        "inu_deleted_messages" to listOf(
            "dialog_id INTEGER", "msg_id INTEGER", "from_id INTEGER", "text TEXT", "date INTEGER",
            "media_path TEXT", "message BLOB", "deleted_at INTEGER",
            "PRIMARY KEY(dialog_id, msg_id)",
        ),
        "inu_edit_history" to listOf(
            "id INTEGER PRIMARY KEY AUTOINCREMENT", "dialog_id INTEGER", "msg_id INTEGER", "text TEXT", "date INTEGER",
            "media_path TEXT", "entities BLOB", "media BLOB", "archived_at INTEGER", "from_id INTEGER DEFAULT 0",
        ),
        "inu_archive_media_tasks" to listOf(
            "dialog_id INTEGER NOT NULL", "msg_id INTEGER NOT NULL", "attempts INTEGER NOT NULL DEFAULT 0",
            "PRIMARY KEY(dialog_id, msg_id)",
        ),
        "inu_kept_media" to listOf(
            "dialog_id INTEGER NOT NULL", "msg_id INTEGER NOT NULL", "name TEXT NOT NULL", "path TEXT",
            "PRIMARY KEY(dialog_id, msg_id, name)",
        ),
        "inu_local_pins" to listOf(
            "scope INTEGER NOT NULL", "dialog_id INTEGER NOT NULL", "pin_order INTEGER NOT NULL",
            "PRIMARY KEY(scope, dialog_id)",
        ),
        "inu_local_folder_chats" to listOf(
            "filter_id INTEGER NOT NULL", "dialog_id INTEGER NOT NULL",
            "PRIMARY KEY(filter_id, dialog_id)",
        ),
        "inu_hidden_dialogs" to listOf("dialog_id INTEGER PRIMARY KEY"),
        "inu_recent_dialogs" to listOf("dialog_id INTEGER PRIMARY KEY", "opened_at INTEGER NOT NULL"),
        "inu_bookmarks" to listOf(
            "dialog_id INTEGER NOT NULL", "msg_id INTEGER NOT NULL", "added_at INTEGER NOT NULL",
            "PRIMARY KEY(dialog_id, msg_id)",
        ),
        "inu_read_times" to listOf(
            "dialog_id INTEGER NOT NULL", "max_id INTEGER NOT NULL", "read_at INTEGER NOT NULL",
            "PRIMARY KEY(dialog_id, max_id)",
        ),
        "inu_contact_changes" to listOf(
            "user_id INTEGER NOT NULL", "field TEXT NOT NULL", "old_value TEXT", "new_value TEXT", "date INTEGER NOT NULL",
        ),
        "inu_presence_watch" to listOf("user_id INTEGER PRIMARY KEY"),
        "inu_presence_logs" to listOf("user_id INTEGER NOT NULL", "status_type TEXT NOT NULL", "timestamp INTEGER NOT NULL"),
    )

    private val INDEXES = listOf(
        "idx_inu_deleted_messages_dialog_date ON inu_deleted_messages(dialog_id, date, msg_id)",
        "idx_inu_deleted_messages_date ON inu_deleted_messages(date)",
        "idx_inu_deleted_messages_deleted_at ON inu_deleted_messages(deleted_at)",
        "idx_inu_deleted_messages_media ON inu_deleted_messages(media_path)",
        "idx_inu_edit_history_message ON inu_edit_history(dialog_id, msg_id, date)",
        "idx_inu_edit_history_dialog_date ON inu_edit_history(dialog_id, date)",
        "idx_inu_edit_history_date ON inu_edit_history(date)",
        "idx_inu_edit_history_archived_at ON inu_edit_history(archived_at)",
        "idx_inu_edit_history_media ON inu_edit_history(media_path)",
        "idx_inu_recent_dialogs_opened ON inu_recent_dialogs(opened_at)",
        "idx_inu_contact_changes_user ON inu_contact_changes(user_id)",
        "idx_inu_presence_logs_user ON inu_presence_logs(user_id)",
        "idx_inu_presence_logs_ts ON inu_presence_logs(timestamp)",
    )

    private val REMOVED_TABLES = listOf("inu_deleted_reactions", "inu_feed_cache", "inu_last_seen", "inu_preserved_messages")
    private val REMOVED_INDEXES = listOf("idx_inu_deleted_messages_dialog", "idx_inu_edit_history", "idx_inu_edit_history_revision")

    fun sync(storage: MessagesStorage) {
        val db = storage.database
        createTable(db, "inu_kv")
        if (InuDatabaseHelper.readKv(db, "version") == VERSION) return

        addEditHistoryId(db)
        for ((table, definitions) in TABLES) {
            createTable(db, table)
            val existing = columnNames(db, table)
            definitions
                .filter { !it.startsWith("PRIMARY KEY") && it.substringBefore(' ') !in existing }
                .forEach { db.exec("ALTER TABLE $table ADD COLUMN $it") }
        }
        INDEXES.forEach { db.exec("CREATE INDEX IF NOT EXISTS $it") }
        REMOVED_TABLES.forEach { db.exec("DROP TABLE IF EXISTS $it") }
        REMOVED_INDEXES.forEach { db.exec("DROP INDEX IF EXISTS $it") }
        db.exec("UPDATE inu_deleted_messages SET deleted_at = date WHERE deleted_at IS NULL")
        db.exec("UPDATE inu_edit_history SET archived_at = date WHERE archived_at IS NULL")

        InuDatabaseHelper.writeKv(db, "version", VERSION)
    }

    // entiny: releases up to 2026-10-09 made edit history without the id key, sqlite cannot add one so the rows move to a new table
    private fun addEditHistoryId(db: SQLiteDatabase) {
        val existing = columnNames(db, "inu_edit_history")
        if (existing.isEmpty() || "id" in existing) return
        val columns = existing.joinToString(", ")
        db.savepoint {
            db.exec("ALTER TABLE inu_edit_history RENAME TO inu_edit_history_old")
            createTable(db, "inu_edit_history")
            db.exec("INSERT INTO inu_edit_history(id, $columns) SELECT rowid, $columns FROM inu_edit_history_old")
            db.exec("DROP TABLE inu_edit_history_old")
        }
    }

    private fun createTable(db: SQLiteDatabase, table: String) {
        db.exec("CREATE TABLE IF NOT EXISTS $table(${TABLES.getValue(table).joinToString(", ")})")
    }

    private fun columnNames(db: SQLiteDatabase, table: String): Set<String> {
        val names = HashSet<String>()
        val cursor = db.queryFinalized("PRAGMA table_info($table)")
        try {
            while (cursor.next()) names.add(cursor.stringValue(1))
        } finally {
            cursor.dispose()
        }
        return names
    }
}

internal fun SQLiteDatabase.exec(sql: String, vararg args: Any?) {
    val statement = executeFast(sql)
    try {
        statement.query(args)
        statement.step()
    } finally {
        statement.dispose()
    }
}

internal fun SQLiteDatabase.savepoint(block: () -> Unit) {
    exec("SAVEPOINT inu")
    try {
        block()
    } catch (e: Throwable) {
        exec("ROLLBACK TO inu")
        throw e
    } finally {
        exec("RELEASE inu")
    }
}
