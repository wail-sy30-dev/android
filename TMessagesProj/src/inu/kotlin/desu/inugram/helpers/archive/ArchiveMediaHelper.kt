package desu.inugram.helpers.archive

import java.io.File
import org.telegram.SQLite.SQLiteDatabase

// Validation does not inspect, migrate, restore or delete legacy archived media.
@Suppress("UNUSED_PARAMETER")
object ArchiveMediaHelper {
    internal const val STARTUP_DELAY_MS = 20_000L
    internal fun archiveRoots(): List<File> = emptyList()
    internal fun scheduleMediaMigration(account: Int) = Unit
    internal fun savedMediaFiles(account: Int, db: SQLiteDatabase): List<File> = emptyList()
    internal fun isDeletableSaved(file: File) = false
    internal fun deleteSavedMediaFile(file: File) = Unit
}
