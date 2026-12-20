package org.blindpilot.android

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationTest {

    @Test
    fun dictatedTextFillsAnEmptyComposer() {
        assertEquals("Hello there", Dictation.append("", "Hello there"))
    }

    @Test
    fun dictatedTextIsTrimmedBeforeAppending() {
        assertEquals("Hello there", Dictation.append("", "  Hello there  "))
    }

    @Test
    fun aSpaceIsInsertedAfterExistingText() {
        assertEquals("Hello there", Dictation.append("Hello", "there"))
        assertEquals("Hello. There", Dictation.append("Hello.", "There"))
    }

    @Test
    fun noExtraSpaceAfterExistingWhitespace() {
        assertEquals("Hello there", Dictation.append("Hello ", "there"))
        assertEquals("Hello\nthere", Dictation.append("Hello\n", "there"))
    }

    @Test
    fun existingTextIsPreservedExactly() {
        assertEquals("Draft:  keep   this spacing please", Dictation.append("Draft:  keep   this spacing", "please"))
    }

    @Test
    fun blankDictationChangesNothing() {
        assertEquals("Hello", Dictation.append("Hello", ""))
        assertEquals("Hello", Dictation.append("Hello", "   "))
        assertEquals("", Dictation.append("", ""))
    }
}
