// DatabaseHelper.kt
package com.example.notes

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.example.notes.sync.RemoteAction
import com.example.notes.sync.SyncItem
import com.example.notes.sync.decideRemote
import com.example.notes.sync.formatLocalTimestamp
import java.util.UUID

class DatabaseHelper(
    context: Context,
    databaseName: String = DATABASE_NAME
) : SQLiteOpenHelper(context, databaseName, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "EInkNotes.db"
        private const val DATABASE_VERSION = 3

        // Notes table
        private const val TABLE_NOTES = "notes"
        private const val COLUMN_ID = "id"
        private const val COLUMN_TITLE = "title"
        private const val COLUMN_CONTENT = "content"
        private const val COLUMN_TIMESTAMP = "timestamp"
        private const val SYNC_COLUMNS = "sync_id TEXT NOT NULL UNIQUE, updated_ms INTEGER NOT NULL, dirty INTEGER NOT NULL DEFAULT 1"
        private const val BLANK = "char(9)||char(10)||char(13)||' '"
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        // Create notes table
        val createNotesTable = """
            CREATE TABLE $TABLE_NOTES (
                $COLUMN_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COLUMN_TITLE TEXT NOT NULL,
                $COLUMN_CONTENT TEXT,
                $COLUMN_TIMESTAMP TEXT NOT NULL,
                $SYNC_COLUMNS
            )
        """.trimIndent()

        db.execSQL(createNotesTable)
        createTaskTables(db)
        db.execSQL("CREATE TABLE sync_tombstones (sync_id TEXT PRIMARY KEY, kind TEXT NOT NULL, deleted_ms INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion !in 1..2 || newVersion != 3) {
            throw SQLiteException("No migration from $oldVersion to $newVersion; notes were not changed")
        }
        // User-approved: v3 adds sync identity, so v1/v2 data is wiped (one transaction with the version bump).
        for (table in listOf(TABLE_NOTES, "tasks", "subtasks", "sync_tombstones")) db.execSQL("DROP TABLE IF EXISTS $table")
        onCreate(db)
    }

    // Note operations
    fun insertNote(title: String, content: String = ""): Long {
        return writeTask { db ->
            val values = ContentValues().apply {
                put(COLUMN_TITLE, title); put(COLUMN_CONTENT, content)
                put(COLUMN_TIMESTAMP, nextTimestamp(db, TABLE_NOTES, COLUMN_TIMESTAMP))
                putNewSyncIdentity()
            }
            db.insertOrThrow(TABLE_NOTES, null, values)
        }
    }

    // List-only projections: at most 200 characters plus an ellipsis; editor reads stay lossless.
    fun getNotePreviews(): List<Note> = readableDatabase.use { db ->
        val query = """
            SELECT $COLUMN_ID,
                substr($COLUMN_TITLE, 1, 200) || CASE WHEN length($COLUMN_TITLE) > 200 THEN '…' ELSE '' END AS $COLUMN_TITLE,
                substr(coalesce($COLUMN_CONTENT, ''), 1,
                    min(200, CASE WHEN instr($COLUMN_CONTENT, char(10)) > 0
                        THEN instr($COLUMN_CONTENT, char(10)) - 1 ELSE length(coalesce($COLUMN_CONTENT, '')) END)) ||
                    CASE WHEN (CASE WHEN instr($COLUMN_CONTENT, char(10)) > 0
                        THEN instr($COLUMN_CONTENT, char(10)) - 1 ELSE length(coalesce($COLUMN_CONTENT, '')) END) > 200
                        THEN '…' ELSE '' END AS $COLUMN_CONTENT,
                $COLUMN_TIMESTAMP
            FROM $TABLE_NOTES ORDER BY $COLUMN_TIMESTAMP DESC, $COLUMN_ID DESC
        """.trimIndent()
        db.rawQuery(query, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Note(
                    cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_ID)),
                    cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TITLE)),
                    cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_CONTENT)) ?: "",
                    cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TIMESTAMP))))
            }
        }
    }

    // Search needs full bodies; the list UI's previews deliberately omit them.
    fun getNotesForSearch(): List<Note> = readableDatabase.use { db ->
        db.rawQuery("SELECT id, title, coalesce(content, ''), timestamp FROM notes", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Note(cursor.getLong(0), cursor.getString(1),
                    cursor.getString(2), cursor.getString(3)))
            }
        }
    }

    fun getNoteById(id: Long): Note? = readableDatabase.use { db ->
        db.query(
            TABLE_NOTES,
            arrayOf(COLUMN_ID, COLUMN_TITLE, COLUMN_CONTENT, COLUMN_TIMESTAMP),
            "$COLUMN_ID=?",
            arrayOf(id.toString()),
            null, null, null
        ).use { cursor ->
            if (cursor.moveToFirst()) Note(id,
                cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TITLE)),
                cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_CONTENT)) ?: "",
                cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TIMESTAMP))) else null
        }
    }

    fun updateNote(id: Long, title: String, content: String): Int {
        return writeTask { db ->
            val values = ContentValues().apply {
                put(COLUMN_TITLE, title); put(COLUMN_CONTENT, content)
                put(COLUMN_TIMESTAMP, nextTimestamp(db, TABLE_NOTES, COLUMN_TIMESTAMP))
            }
            db.update(TABLE_NOTES, values, "$COLUMN_ID=?", arrayOf(id.toString())).also { touch(db, TABLE_NOTES, id, it) }
        }
    }

    fun appendNote(id: Long, entry: String): Boolean = writeTask { db ->
        val current = db.rawQuery("SELECT $COLUMN_CONTENT FROM $TABLE_NOTES WHERE $COLUMN_ID = ?",
            arrayOf(id.toString())).use { cursor ->
            if (!cursor.moveToFirst()) return@writeTask false
            cursor.getString(0).orEmpty()
        }
        val body = if (current.isEmpty()) "\n$entry" else "$current\n\n$entry"
        val updated = db.update(TABLE_NOTES, ContentValues().apply {
            put(COLUMN_CONTENT, body)
            put(COLUMN_TIMESTAMP, nextTimestamp(db, TABLE_NOTES, COLUMN_TIMESTAMP))
        }, "$COLUMN_ID = ?", arrayOf(id.toString()))
        touch(db, TABLE_NOTES, id, updated)
        updated == 1
    }

    fun deleteNotes(noteIds: List<Long>): Int = writeTask { db -> deleteRows(db, TABLE_NOTES, "note", noteIds) }

    private fun createTaskTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                text TEXT NOT NULL CHECK(length(trim(text, char(9)||char(10)||char(13)||' ')) > 0),
                completed INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
                updated_at TEXT NOT NULL,
                $SYNC_COLUMNS
            )
        """.trimIndent())
    }

    // Blank drafts are ignored; original nonblank text is stored without normalization.
    fun insertTask(text: String, completed: Boolean = false): Long? {
        if (text.isBlank()) return null
        return writeTask { db ->
            db.insertOrThrow("tasks", null, ContentValues().apply {
                put("text", text)
                put("completed", completed)
                put("updated_at", nextTimestamp(db, "tasks", "updated_at"))
                putNewSyncIdentity()
            })
        }
    }

    fun getTaskById(id: Long): TaskItem? = readableDatabase.use { db ->
        db.rawQuery("SELECT id, text, completed, updated_at FROM tasks WHERE id=?",
            arrayOf(id.toString())).use { cursor ->
            if (cursor.moveToFirst()) TaskItem(cursor.getLong(0), cursor.getString(1),
                cursor.getInt(2) != 0, cursor.getString(3)) else null
        }
    }

    fun getTaskSummaries(): List<TaskSummary> = readableDatabase.use { db ->
        db.rawQuery("""
            SELECT id, text, completed, updated_at FROM tasks
            ORDER BY completed ASC, updated_at DESC, id DESC
        """.trimIndent(), null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(TaskSummary(
                    TaskItem(cursor.getLong(0), cursor.getString(1), cursor.getInt(2) != 0,
                        cursor.getString(3))))
            }
        }
    }

    fun updateTask(id: Long, text: String): Int {
        if (text.isBlank()) return 0
        return writeTask { db ->
            db.update("tasks", ContentValues().apply {
                put("text", text)
                put("updated_at", nextTimestamp(db, "tasks", "updated_at"))
            }, "id=?", arrayOf(id.toString())).also { touch(db, "tasks", id, it) }
        }
    }

    fun setTaskCompleted(id: Long, completed: Boolean): Int = writeTask { db ->
        db.update("tasks", ContentValues().apply {
            put("completed", completed)
            put("updated_at", nextTimestamp(db, "tasks", "updated_at"))
        }, "id=?", arrayOf(id.toString())).also { touch(db, "tasks", id, it) }
    }

    fun deleteTask(id: Long): Int = writeTask { db -> deleteRows(db, "tasks", "task", listOf(id)) }

    fun deleteTasks(ids: List<Long>): Int = writeTask { db -> deleteRows(db, "tasks", "task", ids) }

    /** Commit one editor snapshot without changing its identity. */
    fun saveTaskDraft(draft: TaskDraft): TaskDraft {
        require(draft.text.isNotBlank()) { "Task text cannot be blank" }
        return writeTask { db ->
            val values = ContentValues().apply {
                put("text", draft.text)
                put("completed", draft.completed)
                put("updated_at", nextTimestamp(db, "tasks", "updated_at"))
            }
            val taskId = draft.id ?: db.insertOrThrow("tasks", null, values.apply { putNewSyncIdentity() })
            if (draft.id != null) {
                val updated = db.update("tasks", values, "id=?", arrayOf(taskId.toString()))
                check(updated == 1) { "Task no longer exists" }
                touch(db, "tasks", taskId, updated)
            }
            draft.copy(id = taskId)
        }
    }

    // ---- Cloud sync ----

    private fun ContentValues.putNewSyncIdentity() {
        put("sync_id", UUID.randomUUID().toString()); put("updated_ms", System.currentTimeMillis()); put("dirty", 1)
    }

    /** Strictly increasing per row so an edit made during a sync never matches the sent updated_ms. */
    private fun touch(db: SQLiteDatabase, table: String, id: Long, updated: Int) {
        if (updated > 0) db.execSQL("UPDATE $table SET updated_ms = MAX(updated_ms + 1, ?), dirty = 1 WHERE id = ?",
            arrayOf(System.currentTimeMillis(), id))
    }

    private fun deleteRows(db: SQLiteDatabase, table: String, kind: String, ids: List<Long>): Int {
        var deleted = 0
        for (id in ids) {
            db.rawQuery("SELECT sync_id, updated_ms FROM $table WHERE id=?", arrayOf(id.toString())).use {
                if (it.moveToFirst()) db.execSQL("INSERT OR REPLACE INTO sync_tombstones VALUES(?, ?, ?)",
                    arrayOf(it.getString(0), kind, maxOf(System.currentTimeMillis(), it.getLong(1) + 1)))
            }
            deleted += db.delete(table, "id=?", arrayOf(id.toString()))
        }
        return deleted
    }

    /** Dirty rows to push; never-edited blank notes (the pre-editor placeholder row) are excluded. */
    fun dirtyRows(): List<SyncItem> = readableDatabase.use { db ->
        buildList {
            db.rawQuery("""SELECT sync_id, title, coalesce(content, ''), updated_ms FROM notes WHERE dirty=1
                AND NOT (trim(title, $BLANK) = '' AND trim(coalesce(content, ''), $BLANK) = '')""", null).use {
                while (it.moveToNext()) add(SyncItem(it.getString(0), "note", it.getString(1), it.getString(2),
                    "", false, it.getLong(3), false))
            }
            db.rawQuery("SELECT sync_id, text, completed, updated_ms FROM tasks WHERE dirty=1", null).use {
                while (it.moveToNext()) add(SyncItem(it.getString(0), "task", "", "", it.getString(1),
                    it.getInt(2) != 0, it.getLong(3), false))
            }
        }
    }

    fun tombstones(): List<SyncItem> = readableDatabase.use { db ->
        db.rawQuery("SELECT sync_id, kind, deleted_ms FROM sync_tombstones", null).use {
            buildList { while (it.moveToNext()) add(SyncItem(it.getString(0), it.getString(1), "", "", "", false,
                it.getLong(2), true)) }
        }
    }

    /** Only clears dirty if the row still has the pushed version; edits made during a sync stay dirty. */
    fun markClean(syncId: String, sentUpdatedMs: Long) = writeTask { db ->
        for (table in listOf(TABLE_NOTES, "tasks")) db.execSQL(
            "UPDATE $table SET dirty=0 WHERE sync_id=? AND updated_ms=?", arrayOf(syncId, sentUpdatedMs))
    }

    fun clearTombstone(syncId: String, deletedMs: Long) = writeTask { db ->
        db.execSQL("DELETE FROM sync_tombstones WHERE sync_id=? AND deleted_ms=?", arrayOf(syncId, deletedMs))
    }

    /** New server: push everything again. */
    fun markAllDirty() = writeTask { db ->
        for (table in listOf(TABLE_NOTES, "tasks")) db.execSQL("UPDATE $table SET dirty=1")
    }

    fun applyRemote(item: SyncItem) = applyRemote(listOf(item))

    /** Applies a pulled batch last-write-wins in one transaction. */
    fun applyRemote(items: List<SyncItem>) = writeTask { db -> items.forEach { applyRemote(db, it) } }

    private fun applyRemote(db: SQLiteDatabase, item: SyncItem) {
        val table = if (item.kind == "note") TABLE_NOTES else if (item.kind == "task") "tasks" else return
        val local = db.rawQuery("SELECT updated_ms FROM $table WHERE sync_id=?", arrayOf(item.id)).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
        val tombstone = db.rawQuery("SELECT deleted_ms FROM sync_tombstones WHERE sync_id=?", arrayOf(item.id)).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
        // The tasks table rejects blank text; skip such a record rather than fail the whole batch.
        val action = if (item.kind == "task" && !item.deleted && item.text.isBlank()) RemoteAction.IGNORE
            else decideRemote(local, tombstone, item)
        when (action) {
            RemoteAction.IGNORE -> Unit
            RemoteAction.DELETE_LOCAL -> db.delete(table, "sync_id=?", arrayOf(item.id))
            RemoteAction.UPSERT -> {
                val values = ContentValues().apply {
                    if (item.kind == "note") { put(COLUMN_TITLE, item.title); put(COLUMN_CONTENT, item.content) }
                    else { put("text", item.text); put("completed", item.completed) }
                    put(if (item.kind == "note") COLUMN_TIMESTAMP else "updated_at", formatLocalTimestamp(item.updatedMs))
                    put("updated_ms", item.updatedMs); put("dirty", 0)
                }
                if (local != null) db.update(table, values, "sync_id=?", arrayOf(item.id))
                else {
                    db.insertOrThrow(table, null, values.apply { put("sync_id", item.id) })
                    db.execSQL("DELETE FROM sync_tombstones WHERE sync_id=?", arrayOf(item.id))
                }
            }
        }
    }

    /** Serialize timestamp allocation and write; same-millisecond uncheck is strictly newest. */
    private fun <T> writeTask(action: (SQLiteDatabase) -> T): T = writableDatabase.use { db ->
        db.beginTransaction()
        try {
            val result = action(db)
            db.setTransactionSuccessful()
            result
        } finally { db.endTransaction() }
    }

    // Locale-neutral logical milliseconds; never rewrite legacy rows.
    private fun nextTimestamp(db: SQLiteDatabase, table: String, column: String): String {
        require((table == TABLE_NOTES && column == COLUMN_TIMESTAMP) || (table == "tasks" && column == "updated_at"))
        return db.rawQuery("""
            SELECT CASE WHEN max($column) >= strftime('%Y-%m-%d %H:%M:%f', 'now', 'localtime')
                THEN strftime('%Y-%m-%d %H:%M:%f', max($column), '+0.001 seconds')
                ELSE strftime('%Y-%m-%d %H:%M:%f', 'now', 'localtime') END FROM $table
        """.trimIndent(), null).use { it.moveToFirst(); checkNotNull(it.getString(0)) }
    }
}
