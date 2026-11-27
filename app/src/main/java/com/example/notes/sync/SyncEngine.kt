package com.example.notes.sync

import android.content.Context
import com.example.notes.DatabaseHelper
import com.example.notes.NotesDataEvents
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class SyncResult { OK, NOT_CONFIGURED, UNAUTHORIZED, IO_ERROR }

object SyncEngine {
    private const val CHUNK = 500
    private val lock = Any()

    /** Blocking; call off the main thread. Runs never overlap. */
    fun run(context: Context): SyncResult = synchronized(lock) {
        val app = context.applicationContext
        val prefs = SyncPrefs(app)
        if (!prefs.configured) { prefs.recordError("Not configured"); return SyncResult.NOT_CONFIGURED }
        try {
            DatabaseHelper(app).use { db ->
                var cursor = prefs.cursor
                val pushes = (db.dirtyRows() + db.tombstones()).chunked(CHUNK).ifEmpty { listOf(emptyList()) }
                for (chunk in pushes) {
                    cursor = exchange(prefs, db, cursor, chunk)
                    prefs.cursor = cursor
                }
                // Pull until the server says nothing more (server pages at 1000 rows).
                while (true) {
                    val before = cursor
                    val more = exchangeMore(prefs, db, cursor)
                    cursor = more.first; prefs.cursor = cursor
                    if (!more.second || cursor == before) break
                }
            }
            prefs.recordSuccess()
            NotesDataEvents.changed()
            SyncResult.OK
        } catch (e: UnauthorizedException) {
            prefs.recordError("Unauthorized: check token"); SyncResult.UNAUTHORIZED
        } catch (e: IOException) {
            prefs.recordError(e.message ?: "Network error"); SyncResult.IO_ERROR
        } catch (e: Exception) {
            prefs.recordError(e.message ?: e.javaClass.simpleName); SyncResult.IO_ERROR
        }
    }

    private class UnauthorizedException : IOException("Unauthorized")

    private fun exchange(prefs: SyncPrefs, db: DatabaseHelper, cursor: Long, chunk: List<SyncItem>): Long {
        val response = post(prefs, encodeRequest(cursor, chunk))
        chunk.forEach { if (it.deleted) db.clearTombstone(it.id, it.updatedMs) else db.markClean(it.id, it.updatedMs) }
        db.applyRemote(response.items)
        return response.cursor
    }

    private fun exchangeMore(prefs: SyncPrefs, db: DatabaseHelper, cursor: Long): Pair<Long, Boolean> {
        val response = post(prefs, encodeRequest(cursor, emptyList()))
        db.applyRemote(response.items)
        return response.cursor to response.more
    }

    private fun post(prefs: SyncPrefs, body: String): SyncResponse {
        val conn = URL(prefs.url.trimEnd('/') + "/api/sync").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"; conn.connectTimeout = 30_000; conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code == 401) throw UnauthorizedException()
            if (code !in 200..299) throw IOException("Server error $code")
            return decodeResponse(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        } finally { conn.disconnect() }
    }
}
