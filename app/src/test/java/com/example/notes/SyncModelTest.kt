package com.example.notes

import com.example.notes.sync.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncModelTest {
    private fun item(ms: Long, deleted: Boolean = false) =
        SyncItem("id", "note", "t", "c", "", false, ms, deleted)

    @Test fun lwwWithLocalRow() {
        assertEquals(RemoteAction.UPSERT, decideRemote(5, null, item(6)))
        assertEquals(RemoteAction.IGNORE, decideRemote(5, null, item(5)))
        assertEquals(RemoteAction.IGNORE, decideRemote(5, null, item(4)))
        assertEquals(RemoteAction.DELETE_LOCAL, decideRemote(5, null, item(6, deleted = true)))
        assertEquals(RemoteAction.IGNORE, decideRemote(5, null, item(4, deleted = true)))
    }

    @Test fun lwwWithoutLocalRow() {
        assertEquals(RemoteAction.UPSERT, decideRemote(null, null, item(1)))
        assertEquals(RemoteAction.IGNORE, decideRemote(null, null, item(1, deleted = true)))
        assertEquals(RemoteAction.IGNORE, decideRemote(null, 10, item(10)))
        assertEquals(RemoteAction.IGNORE, decideRemote(null, 10, item(9)))
        assertEquals(RemoteAction.UPSERT, decideRemote(null, 10, item(11)))
    }

    @Test fun jsonRoundTrip() {
        val a = SyncItem("11111111-1111-1111-1111-111111111111", "task", "", "", "do \"it\"\n", true, 99, false)
        val req = org.json.JSONObject(encodeRequest(7, listOf(a)))
        assertEquals(7, req.getLong("cursor"))
        assertEquals(99, req.getJSONArray("changes").getJSONObject(0).getLong("updated_ms"))
        val resp = decodeResponse("""{"cursor":12,"more":true,"items":[{"id":"x","kind":"note","title":"T","content":"C",
            "text":"","completed":false,"updated_ms":5,"deleted":true,"seq":12}]}""")
        assertEquals(12, resp.cursor); assertEquals(true, resp.more)
        assertEquals(SyncItem("x", "note", "T", "C", "", false, 5, true), resp.items.single())
    }
}
