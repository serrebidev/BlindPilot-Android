package org.blindpilot.android

import org.junit.Assert.*
import org.junit.Test

class FeedbackTest {
    @Test fun partialWordAndFinalTail() {
        val cursor = ReplyCursor()
        assertEquals("One", cursor.next(1, "One tw", false))
        assertEquals("", cursor.next(1, "One tw", false))
        assertEquals("two", cursor.next(1, "One two", true))
        assertEquals("", cursor.next(1, "One two", true))
        assertEquals("New", cursor.next(2, "New", true))
    }
    @Test fun longWordKeepsSurrogatePairs() {
        val cursor = ReplyCursor()
        val text = "x".repeat(399) + "😀" + "y".repeat(800)
        val parts = generateSequence { cursor.next(1, text, true).ifEmpty { null } }.take(6).toList()
        assertTrue(parts.all { it.length <= 400 && !it.last().isHighSurrogate() })
        assertEquals(text, parts.joinToString(""))
    }
    @Test fun eventSettings() {
        assertEquals("complete", statusEvent("Other: Response complete"))
        assertEquals("error", statusEvent("Other: Error: failed"))
        assertEquals("sent", statusEvent("Sent: Thinking"))
        assertTrue(defaultSounds.all { it.key in speechEvents && it.value in tonesByIndex.indices })
        assertEquals(soundNames.size, tonesByIndex.size)
    }
}
