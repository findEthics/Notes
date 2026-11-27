package com.example.notes

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FoundationDatabaseTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "foundation-${UUID.randomUUID()}.db"
    private val helper = DatabaseHelper(context, name)

    @After
    fun cleanup() {
        helper.close()
        context.deleteDatabase(name)
    }

    private fun seedV1(conflictingTasks: Boolean = false) {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "title TEXT NOT NULL, content TEXT, timestamp TEXT NOT NULL)")
            db.execSQL("INSERT INTO notes VALUES(7, '  title  ', NULL, '2001-02-03 04:05:06')")
            db.execSQL("INSERT INTO notes VALUES(42, '', ?, '2025-12-31 23:59:59')",
                arrayOf("Preview\n" + "x".repeat(50_000)))
            db.execSQL("INSERT INTO notes VALUES(108, '☐ literal', '\nBody', '1999-01-01 00:00:00')")
            db.execSQL("INSERT INTO notes VALUES(257, 'deleted', '', '2026-01-01 00:00:00')")
            db.execSQL("DELETE FROM notes WHERE id=257")
            if (conflictingTasks) db.execSQL("CREATE TABLE tasks(marker TEXT)")
            db.version = 1
        }
    }

    private fun raw() = SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null,
        SQLiteDatabase.OPEN_READWRITE)

    private fun snapshot(): List<List<String?>> = raw().use { db ->
        buildList {
            add(listOf("version", db.version.toString()))
            for (sql in listOf("SELECT type, name, sql FROM sqlite_master ORDER BY type, name",
                "SELECT id, title, content, timestamp FROM notes ORDER BY id",
                "SELECT name, seq FROM sqlite_sequence ORDER BY name")) {
                db.rawQuery(sql, null).use { c ->
                    while (c.moveToNext()) add((0 until c.columnCount).map {
                        if (c.isNull(it)) null else c.getString(it)
                    })
                }
            }
        }
    }

    private fun notes(): List<List<String?>> = raw().use { db ->
        db.rawQuery("SELECT id, title, content, timestamp FROM notes ORDER BY id", null).use { c ->
            buildList {
                while (c.moveToNext()) add((0 until c.columnCount).map {
                    if (c.isNull(it)) null else c.getString(it)
                })
            }
        }
    }

    private fun seedV2() {
        seedV1()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE tasks(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL, " +
                "completed INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL)")
            db.execSQL("INSERT INTO tasks(text, updated_at) VALUES('old task', '2001-01-01 00:00:00')")
            db.execSQL("CREATE TABLE subtasks(marker TEXT)")
            db.version = 2
        }
    }

    private fun assertWipedV3() {
        helper.writableDatabase.use { db ->
            assertEquals(3, db.version)
            db.rawQuery("PRAGMA foreign_keys", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
        }
        raw().use { db ->
            for (table in listOf("notes", "tasks")) {
                db.rawQuery("SELECT count(*) FROM $table", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
                db.rawQuery("SELECT sync_id, updated_ms, dirty FROM $table", null).close() // columns exist
            }
            db.rawQuery("SELECT sync_id, kind, deleted_ms FROM sync_tombstones", null).close()
            db.rawQuery("SELECT name FROM sqlite_master WHERE name='subtasks'", null).use { assertFalse(it.moveToFirst()) }
        }
        assertTrue(helper.getNotePreviews().isEmpty())
        assertTrue(helper.getTaskSummaries().isEmpty())
        assertEquals(1L, helper.insertNote("next", "body")) // AUTOINCREMENT restarts after the wipe
    }

    @Test
    fun upgradeFromV1WipesToEmptyV3() { seedV1(); assertWipedV3() }

    @Test
    fun upgradeFromV2WipesToEmptyV3() { seedV2(); assertWipedV3() }

    @Test
    fun upgradeFromV1WithConflictingTasksTableStillSucceeds() { seedV1(conflictingTasks = true); assertWipedV3() }

    @Test
    fun freshV3AndExistingNoteCrudRemainCompatible() {
        helper.readableDatabase.use { assertEquals(3, it.version) }
        val id = helper.insertNote("title", "first\nsecond")
        assertEquals(1L, id)
        assertEquals("first", helper.getNotePreviews().single().content)
        assertEquals("first\nsecond", helper.getNoteById(id)!!.content)
        assertEquals(1, helper.updateNote(id, "edited", "body"))
        assertEquals("edited", helper.getNoteById(id)!!.title)
        assertEquals(0, helper.updateNote(900, "missing", "body"))
        assertEquals(1, helper.deleteNotes(listOf(id, id, 900)))
        assertNull(helper.getNoteById(id))
        assertTrue(helper.getNotePreviews().isEmpty())
        assertTrue(helper.getTaskSummaries().isEmpty())
    }

    private fun unsupported(version: Int) = object : SQLiteOpenHelper(context, name, null, version) {
        override fun onCreate(db: SQLiteDatabase) = error("Fixture already exists")
        override fun onConfigure(db: SQLiteDatabase) = helper.onConfigure(db)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
            helper.onUpgrade(db, oldVersion, newVersion)
    }

    @Test
    fun unsupportedFutureUpgradeRejectsAndPreservesV3Data() {
        helper.insertNote("keep", "body")
        val task = helper.insertTask("keep task")!!
        val before = snapshot()
        assertThrows(SQLiteException::class.java) { unsupported(4).use { it.writableDatabase } }
        assertEquals(before, snapshot())
        assertNotNull(helper.getTaskById(task))
    }

    @Test
    fun invalidUpgradePairsAreRejectedWithoutMutatingOpenDatabase() {
        seedV1()
        val before = snapshot()
        raw().use { db ->
            for ((old, new) in listOf(0 to 3, 3 to 3, 3 to 2, 4 to 3, 1 to 2, 2 to 4)) {
                assertThrows(SQLiteException::class.java) { helper.onUpgrade(db, old, new) }
            }
        }
        assertEquals(before, snapshot())
    }

    @Test
    fun downgradeIsRejected() {
        helper.insertNote("keep", "body")
        helper.close()
        assertThrows(SQLiteException::class.java) {
            object : SQLiteOpenHelper(context, name, null, 2) {
                override fun onCreate(db: SQLiteDatabase) {}
                override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
            }.use { it.writableDatabase }
        }
    }

    // ---- sync helpers ----

    private fun rowSync(table: String, id: Long): Triple<String, Long, Int> = raw().use { db ->
        db.rawQuery("SELECT sync_id, updated_ms, dirty FROM $table WHERE id=$id", null).use {
            it.moveToFirst(); Triple(it.getString(0), it.getLong(1), it.getInt(2))
        }
    }

    private fun syncItem(id: String, ms: Long, kind: String = "note", deleted: Boolean = false, text: String = "remote") =
        com.example.notes.sync.SyncItem(id, kind, if (kind == "note") text else "", if (kind == "note") "body" else "",
            if (kind == "task") text else "", false, ms, deleted)

    @Test
    fun insertSetsSyncIdentityAndDirty() {
        val id = helper.insertNote("t", "c")
        val (syncId, ms, dirty) = rowSync("notes", id)
        assertEquals(36, syncId.length); assertTrue(ms > 0); assertEquals(1, dirty)
        val other = rowSync("notes", helper.insertNote("t2", "c"))
        assertNotEquals(syncId, other.first)
        assertEquals(setOf(syncId, other.first), helper.dirtyRows().map { it.id }.toSet())
    }

    @Test
    fun updatesBumpUpdatedMsAndRedirty() {
        val note = helper.insertNote("t", "c")
        val task = helper.insertTask("x")!!
        for (kind in listOf("notes" to note, "tasks" to task)) {
            val (syncId, ms, _) = rowSync(kind.first, kind.second)
            helper.markClean(syncId, ms)
            assertEquals(0, rowSync(kind.first, kind.second).third)
        }
        helper.updateNote(note, "t2", "c2")
        helper.setTaskCompleted(task, true)
        for (kind in listOf("notes" to note, "tasks" to task)) {
            assertEquals(1, rowSync(kind.first, kind.second).third)
        }
        val before = rowSync("notes", note).second
        helper.appendNote(note, "more")
        assertTrue(rowSync("notes", note).second > before)
        val ms = rowSync("tasks", task).second
        helper.updateTask(task, "y"); assertTrue(rowSync("tasks", task).second > ms)
        val draft = helper.saveTaskDraft(TaskDraft(task, "z", false)); assertEquals(task, draft.id)
        assertEquals(1, rowSync("tasks", task).third)
    }

    @Test
    fun deleteWritesTombstonesAndMarkCleanIgnoresStaleVersion() {
        val note = helper.insertNote("t", "c")
        val task = helper.insertTask("x")!!
        val noteSync = rowSync("notes", note).first
        val taskSync = rowSync("tasks", task).first
        helper.deleteNotes(listOf(note)); helper.deleteTask(task)
        assertEquals(mapOf(noteSync to "note", taskSync to "task"), helper.tombstones().associate { it.id to it.kind })
        assertTrue(helper.tombstones().all { it.deleted })
        val t = helper.tombstones().first()
        helper.clearTombstone(t.id, t.updatedMs - 1) // stale: stays
        assertEquals(2, helper.tombstones().size)
        helper.clearTombstone(t.id, t.updatedMs)
        assertEquals(1, helper.tombstones().size)

        val n2 = helper.insertNote("a", "b")
        val (s2, sent, _) = rowSync("notes", n2)
        helper.updateNote(n2, "a2", "b") // edited "during sync"
        helper.markClean(s2, sent)
        assertEquals(1, rowSync("notes", n2).third)
    }

    @Test
    fun blankNotesAreNeverPushed() {
        helper.insertNote("", "")
        helper.insertNote("  ", "\n ")
        val real = helper.insertNote("", "body only")
        assertEquals(listOf(rowSync("notes", real).first), helper.dirtyRows().map { it.id })
    }

    @Test
    fun applyRemoteInsertUpdateDeleteAndIgnoreOlder() {
        val sid = "11111111-1111-1111-1111-111111111111"
        helper.applyRemote(syncItem(sid, 1000))
        val note = helper.getNotePreviews().single()
        assertEquals("remote", note.title)
        assertEquals(com.example.notes.sync.formatLocalTimestamp(1000), note.timestamp)
        val id = note.id
        assertEquals(0, rowSync("notes", id).third)
        assertEquals(1000L, rowSync("notes", id).second)

        helper.applyRemote(syncItem(sid, 999, text = "older")) // ignored
        assertEquals("remote", helper.getNoteById(id)!!.title)
        helper.applyRemote(syncItem(sid, 1000, text = "equal")) // ignored
        assertEquals("remote", helper.getNoteById(id)!!.title)
        helper.applyRemote(syncItem(sid, 2000, text = "newer"))
        assertEquals("newer", helper.getNoteById(id)!!.title)
        assertEquals(2000L, rowSync("notes", id).second)

        helper.applyRemote(syncItem(sid, 3000, deleted = true))
        assertNull(helper.getNoteById(id))
        assertTrue(helper.tombstones().isEmpty()) // remote deletes leave no tombstone

        helper.applyRemote(syncItem(sid, 3000, deleted = true)) // tombstone from server for unknown row: skipped
        assertTrue(helper.getNotePreviews().isEmpty())
    }

    @Test
    fun tombstoneBlocksOlderRemoteButNotNewer() {
        val note = helper.insertNote("t", "c")
        val sid = rowSync("notes", note).first
        helper.deleteNotes(listOf(note))
        val deletedMs = helper.tombstones().single().updatedMs
        helper.applyRemote(syncItem(sid, deletedMs))
        assertTrue(helper.getNotePreviews().isEmpty())
        helper.applyRemote(syncItem(sid, deletedMs + 1))
        assertEquals(1, helper.getNotePreviews().size)
        assertTrue(helper.tombstones().isEmpty())
    }

    @Test
    fun applyRemoteTasksAndBlankTaskIsSkipped() {
        val sid = "22222222-2222-2222-2222-222222222222"
        helper.applyRemote(syncItem(sid, 10, kind = "task", text = "do it"))
        assertEquals("do it", helper.getTaskSummaries().single().task.text)
        helper.applyRemote(listOf(syncItem("33333333-3333-3333-3333-333333333333", 10, kind = "task", text = " ")))
        assertEquals(1, helper.getTaskSummaries().size)
        helper.markAllDirty()
        assertEquals(1, helper.dirtyRows().size)
    }

    @Test
    fun tasksHaveStableIdsCompletionAndSummaries() {
        val task = helper.insertTask("  parent  ")!!
        val other = helper.insertTask("other", true)!!
        assertEquals(1, helper.updateTask(task, "renamed"))
        assertEquals(1, helper.setTaskCompleted(task, true))
        assertEquals(1, helper.setTaskCompleted(task, false))
        val summary = helper.getTaskSummaries().single { it.task.id == task }
        assertEquals("renamed", summary.task.text)
        assertFalse(summary.task.completed)
        assertTrue(summary.task.updatedAt.isNotBlank())
        helper.close()
        DatabaseHelper(context, name).use { reopened ->
            assertEquals("renamed", reopened.getTaskById(task)!!.text)
            assertFalse(reopened.getTaskById(task)!!.completed)
            assertEquals(1, reopened.deleteTask(task))
            assertEquals(0, reopened.deleteTask(task))
            assertNotNull(reopened.getTaskById(other))
        }
        assertEquals(other, helper.getTaskSummaries().single().task.id)
        assertEquals(0, helper.setTaskCompleted(900, true))
        assertEquals(0, helper.updateTask(900, "missing"))
    }

    @Test
    fun blankDraftsAreIgnoredAndChecksAreEnforced() {
        assertNull(helper.insertTask(" \t\r\n\u2003"))
        assertTrue(helper.getTaskSummaries().isEmpty())
        val task = helper.insertTask("parent")!!
        assertEquals(0, helper.updateTask(task, "\n"))
        helper.writableDatabase.use { db ->
            for (sql in listOf("UPDATE tasks SET completed=2", "UPDATE tasks SET text=' '",
                "UPDATE tasks SET text=NULL")) {
                assertThrows(SQLiteException::class.java) { db.execSQL(sql) }
            }
        }
        assertEquals("parent", helper.getTaskById(task)!!.text)
    }

    @Test
    fun batchTaskDeleteCountsRowsAndRollsBackOnInjectedFailure() {
        val a = helper.insertTask("first", true)!!
        val b = helper.insertTask("second", true)!!
        val keep = helper.insertTask("unchecked")!!
        val before = helper.getTaskSummaries()
        helper.writableDatabase.use { db ->
            db.execSQL("CREATE TRIGGER reject_batch_delete BEFORE DELETE ON tasks " +
                "WHEN OLD.id=$b BEGIN SELECT RAISE(ABORT, 'injected batch failure'); END")
        }
        assertThrows(SQLiteException::class.java) { helper.deleteTasks(listOf(a, b)) }
        assertEquals(before, helper.getTaskSummaries())
        helper.writableDatabase.use { it.execSQL("DROP TRIGGER reject_batch_delete") }
        assertEquals(0, helper.deleteTasks(emptyList()))
        assertEquals(2, helper.deleteTasks(listOf(a, b, a, 900)))
        assertEquals(listOf(keep), helper.getTaskSummaries().map { it.task.id })
    }

    @Test
    fun multiNoteDeleteAndTaskDeleteAreAtomicOnInjectedFailure() {
        val a = helper.insertNote("a", "body")
        val b = helper.insertNote("b", "body")
        val task = helper.insertTask("parent")!!
        helper.writableDatabase.use { db ->
            db.execSQL("CREATE TRIGGER reject_note_delete BEFORE DELETE ON notes " +
                "WHEN OLD.id=$b BEGIN SELECT RAISE(ABORT, 'injected note failure'); END")
            db.execSQL("CREATE TRIGGER reject_task_delete BEFORE DELETE ON tasks " +
                "BEGIN SELECT RAISE(ABORT, 'injected delete failure'); END")
        }
        assertThrows(SQLiteException::class.java) { helper.deleteNotes(listOf(a, b)) }
        assertEquals(listOf(a, b), helper.getNotePreviews().map { it.id }.sorted())
        assertThrows(SQLiteException::class.java) { helper.deleteTask(task) }
        assertNotNull(helper.getTaskById(task))
    }
}
