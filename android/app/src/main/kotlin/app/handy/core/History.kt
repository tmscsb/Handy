package app.handy.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class HistoryEntry(
    val id: Long,
    /** Unix seconds. */
    val timestamp: Long,
    val saved: Boolean,
    val text: String,
    val language: String?,
    val fileName: String,
)

/** Which entries the retention setting removes. Starred entries always stay. [entries] is newest first. */
fun expired(entries: List<HistoryEntry>, retention: Retention, limit: Int, now: Long): List<HistoryEntry> {
    val unsaved = entries.filterNot(HistoryEntry::saved)
    return when (retention) {
        Retention.FOREVER -> emptyList()
        Retention.OFF -> unsaved
        Retention.LIMIT -> unsaved.drop(limit.coerceAtLeast(0))
        else -> unsaved.filter { it.timestamp < now - retention.seconds!! }
    }
}

/** Transcripts (and, if the user asks for it, their audio) in the app's private storage. */
class History(context: Context, private val recordings: File) {
    private val db = object : SQLiteOpenHelper(context, "history.db", null, 1) {
        init {
            // Deleted transcripts would live on in this log.
            setWriteAheadLoggingEnabled(false)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            // Overwrite deleted transcripts instead of leaving them in free pages.
            db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) = db.execSQL(
            """CREATE TABLE transcription_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_name TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                saved BOOLEAN NOT NULL DEFAULT 0,
                transcription_text TEXT NOT NULL,
                language TEXT
            )""",
        )

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private val state = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = state.asStateFlow()

    @Synchronized
    fun reload() {
        state.value = db.readableDatabase.rawQuery(
            "SELECT id, timestamp, saved, transcription_text, language, file_name FROM transcription_history ORDER BY timestamp DESC, id DESC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(HistoryEntry(c.getLong(0), c.getLong(1), c.getInt(2) != 0, c.getString(3), c.getString(4), c.getString(5)))
                }
            }
        }
    }

    @Synchronized
    fun add(text: String, language: String?, audio: ShortArray?, settings: Settings, now: Long = System.currentTimeMillis()) {
        if (settings.retention == Retention.OFF) return
        var fileName = ""
        if (settings.keepAudio && audio != null && audio.isNotEmpty()) {
            fileName = "handy-$now.wav"
            recordings.mkdirs()
            Wav.write(File(recordings, fileName), audio)
        }
        db.writableDatabase.insert("transcription_history", null, ContentValues().apply {
            put("file_name", fileName)
            put("timestamp", now / 1000)
            put("transcription_text", text)
            put("language", language)
        })
        reload()
        prune(settings, now)
    }

    @Synchronized
    fun prune(settings: Settings, now: Long = System.currentTimeMillis()) {
        val old = expired(state.value, settings.retention, settings.historyLimit, now / 1000)
        old.forEach(::remove)
        if (old.isNotEmpty()) reload()
    }

    @Synchronized
    fun updateText(id: Long, text: String, language: String?) {
        db.writableDatabase.update("transcription_history", ContentValues().apply {
            put("transcription_text", text)
            put("language", language)
        }, "id = ?", arrayOf(id.toString()))
        reload()
    }

    @Synchronized
    fun setSaved(id: Long, saved: Boolean) {
        db.writableDatabase.update("transcription_history", ContentValues().apply { put("saved", saved) }, "id = ?", arrayOf(id.toString()))
        reload()
    }

    @Synchronized
    fun delete(entry: HistoryEntry) {
        remove(entry)
        reload()
    }

    @Synchronized
    fun clear() {
        state.value.forEach(::remove)
        recordings.deleteRecursively()
        reload()
    }

    fun audioFile(entry: HistoryEntry): File? =
        entry.fileName.takeIf(String::isNotEmpty)?.let { File(recordings, it) }?.takeIf(File::exists)

    private fun remove(entry: HistoryEntry) {
        db.writableDatabase.delete("transcription_history", "id = ?", arrayOf(entry.id.toString()))
        if (entry.fileName.isNotEmpty()) File(recordings, entry.fileName).delete()
    }
}
