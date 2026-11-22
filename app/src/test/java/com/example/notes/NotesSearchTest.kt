package com.example.notes

import org.junit.Assert.*
import org.junit.Test

class NotesSearchTest {
    @Test fun tokensAreUnicodeDistinctBoundedAndRootLowercase() {
        assertEquals(listOf("äpfel", "über", "12", "three", "four", "five", "six", "seven"),
            NotesSearch.tokens("ÄPFEL äpfel, ÜBER a 1 12 three four five six seven eight nine"))
        assertTrue(NotesSearch.tokens("! a 1").isEmpty())
    }

    @Test fun titleHitsOutweighBodyAndZeroScoresAreExcluded() {
        val notes = listOf(Note(1, "Trip", "", "1"), Note(2, "", "trip plan", "9"),
            Note(3, "Else", "unrelated", "99"))
        assertEquals(listOf(1L, 2L), NotesSearch.search(notes, "TRIP").map { it.id })
        assertTrue(NotesSearch.search(notes, " ").isEmpty())
        assertTrue(NotesSearch.search(notes, "nomatch").isEmpty())
    }

    @Test fun tiesUseStoredSortableTimestampThenIdAndOnlyTopThree() {
        val notes = listOf(Note(1, "hit", "", "2026-11-09 01:00:00.000"), Note(2, "hit", "", "2026-11-10 01:00:00.000"),
            Note(3, "hit", "", "2026-11-10 01:00:00.000"), Note(4, "hit", "", "2026-11-08 01:00:00.000"))
        assertEquals(listOf(3L, 2L, 1L), NotesSearch.search(notes, "hit").map { it.id })
    }

    @Test fun excerptsIncludeHitAndCutEdgesWithinSixHundredCharacters() {
        val body = "a".repeat(800) + "needle" + "b".repeat(800)
        val excerpt = NotesSearch.excerpt(body, listOf("needle"))
        assertTrue(excerpt.startsWith("…")); assertTrue(excerpt.endsWith("…"))
        assertTrue(excerpt.contains("needle")); assertTrue(excerpt.length <= 600)
        assertEquals("short", NotesSearch.excerpt("short", listOf("absent")))
        assertEquals("a".repeat(599) + "…", NotesSearch.excerpt(body, emptyList()))
    }

    @Test fun fallbackTitleUsesFirstLineAndBoundsBothForms() {
        assertEquals("first line", NotesSearch.title(Note(1, "", " first line \nsecond", "1")))
        assertEquals("Untitled", NotesSearch.title(Note(1, "", "", "1")))
        assertTrue(NotesSearch.title(Note(1, "t".repeat(200), "", "1")).length <= 120)
    }

    @Test fun tasksAreOpenFirstWithIndependentCapsAndTruncation() {
        val tasks = (1L..45).map { TaskItem(it, "x".repeat(350), false, "2026-11-20 01:00:%02d.000".format(it)) } +
            (46L..60).map { TaskItem(it, "done", true, "2026-11-21 01:00:%02d.000".format(it - 46)) }
        val open = NotesSearch.tasks(tasks, false)
        assertEquals(30, open.size); assertEquals(45L, open.first().id)
        assertEquals(300, open.first().text.length); assertTrue(open.first().text.endsWith("…"))
        val all = NotesSearch.tasks(tasks, true)
        assertEquals(40, all.size); assertTrue(all.take(30).none { it.completed })
        assertEquals(60L, all[30].id); assertTrue(all.drop(30).all { it.completed })
    }
}
