package com.example.notes.sync

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One record on the wire; same fields as the server's `items` row (minus seq). */
data class SyncItem(
    val id: String,
    val kind: String,
    val title: String,
    val content: String,
    val text: String,
    val completed: Boolean,
    val updatedMs: Long,
    val deleted: Boolean
)

enum class RemoteAction { IGNORE, DELETE_LOCAL, UPSERT }

/**
 * Last-write-wins. [localUpdatedMs] is the local row's updated_ms (null = no row),
 * [tombstoneMs] the local deletion time for this id (null = none).
 */
fun decideRemote(localUpdatedMs: Long?, tombstoneMs: Long?, remote: SyncItem): RemoteAction = when {
    localUpdatedMs != null ->
        if (remote.updatedMs <= localUpdatedMs) RemoteAction.IGNORE
        else if (remote.deleted) RemoteAction.DELETE_LOCAL else RemoteAction.UPSERT
    remote.deleted -> RemoteAction.IGNORE
    tombstoneMs != null && tombstoneMs >= remote.updatedMs -> RemoteAction.IGNORE
    else -> RemoteAction.UPSERT
}

/** Display timestamp in the app's existing `yyyy-MM-dd HH:mm:ss.SSS` local format. */
fun formatLocalTimestamp(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(ms))

fun encodeRequest(cursor: Long, changes: List<SyncItem>): String = JSONObject().apply {
    put("cursor", cursor)
    put("changes", JSONArray().apply { changes.forEach { put(JSONObject().apply {
        put("id", it.id); put("kind", it.kind); put("title", it.title); put("content", it.content)
        put("text", it.text); put("completed", it.completed); put("updated_ms", it.updatedMs)
        put("deleted", it.deleted)
    }) } })
}.toString()

data class SyncResponse(val cursor: Long, val more: Boolean, val items: List<SyncItem>)

fun decodeResponse(json: String): SyncResponse {
    val o = JSONObject(json)
    val arr = o.getJSONArray("items")
    return SyncResponse(o.getLong("cursor"), o.optBoolean("more", false), List(arr.length()) {
        arr.getJSONObject(it).let { r -> SyncItem(r.getString("id"), r.getString("kind"), r.optString("title"),
            r.optString("content"), r.optString("text"), r.optBoolean("completed"), r.getLong("updated_ms"),
            r.optBoolean("deleted")) }
    })
}
