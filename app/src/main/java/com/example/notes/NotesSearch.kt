package com.example.notes

import java.util.Locale

internal object NotesSearch {
    fun tokens(query: String): List<String> = query.lowercase(Locale.ROOT)
        .split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.length >= 2 }.distinct().take(8)

    fun search(notes: List<Note>, query: String): List<Note> {
        val tokens = tokens(query)
        if (tokens.isEmpty()) return emptyList()
        return notes.map { note ->
            val title = note.title.lowercase(Locale.ROOT)
            val content = note.content.lowercase(Locale.ROOT)
            note to (3 * tokens.count { it in title } + tokens.count { it in content })
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Note, Int>> { it.second }
                .thenByDescending { it.first.timestamp }.thenByDescending { it.first.id })
            .take(3).map { it.first }
    }

    fun excerpt(content: String, tokens: List<String>): String {
        val first = tokens.map { content.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
        val start = (first - 150).coerceAtLeast(0)
        val prefix = if (start > 0) "…" else ""
        val room = 600 - prefix.length
        val cut = content.length - start > room
        return prefix + content.substring(start, minOf(content.length, start + room - if (cut) 1 else 0)) +
            if (cut) "…" else ""
    }

    fun title(note: Note): String = bounded(note.title.ifBlank {
        note.content.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { "Untitled" }
    }, 120)

    fun tasks(tasks: List<TaskItem>, includeCompleted: Boolean): List<TaskItem> {
        val sorted = tasks.sortedWith(compareByDescending<TaskItem> { it.updatedAt }.thenByDescending { it.id })
        return (sorted.filterNot { it.completed }.take(30) +
            if (includeCompleted) sorted.filter { it.completed }.take(10) else emptyList())
            .map { it.copy(text = bounded(it.text, 300)) }
    }

    private fun bounded(text: String, limit: Int) = if (text.length <= limit) text else text.take(limit - 1) + "…"
}
