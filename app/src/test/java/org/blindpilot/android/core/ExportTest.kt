package org.blindpilot.android.core

import org.junit.Assert.*
import org.junit.Test

class ExportTest {
    private val messages = listOf(
        ChatMessage("user", "Hi <there> & friends", listOf(Attachment("notes.txt", "text/plain", "/tmp/notes.txt"))),
        ChatMessage("assistant", "First line\n\nSecond paragraph\n\n```kotlin\nval x = 1 < 2\n```"),
    )

    @Test fun markdownHasTitleHeadingsAndAttachmentNames() {
        val text = Export.markdown("My chat", messages)
        assertTrue(text.startsWith("# My chat"))
        assertTrue(text.contains("## You"))
        assertTrue(text.contains("## Assistant"))
        assertTrue(text.contains("Attachments: notes.txt"))
    }

    @Test fun plainTextUsesSpeakerBlocks() {
        val text = Export.plainText("My chat", messages)
        assertTrue(text.contains("You:\nHi <there> & friends"))
        assertTrue(text.contains("Assistant:\nFirst line"))
        assertTrue(text.contains("Attachments: notes.txt"))
    }

    @Test fun htmlEscapesTextAndWrapsCodeAndParagraphs() {
        val text = Export.html("My <chat>", messages)
        assertTrue(text.contains("<h1>My &lt;chat&gt;</h1>"))
        assertTrue(text.contains("<h2>You</h2>"))
        assertTrue(text.contains("<p>Hi &lt;there&gt; &amp; friends</p>"))
        assertTrue(text.contains("<p>First line</p>"))
        assertTrue(text.contains("<p>Second paragraph</p>"))
        assertTrue(text.contains("<pre><code>val x = 1 &lt; 2</code></pre>"))
        assertTrue(text.contains("<p>Attachments: notes.txt</p>"))
        assertFalse(text.contains("Hi <there>"))
    }
}
