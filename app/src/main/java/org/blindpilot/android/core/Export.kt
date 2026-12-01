package org.blindpilot.android.core

/** Pure conversation formatting for export and copy. Attachment names are listed; attachment bytes are never exported. */
object Export {
    private fun who(message: ChatMessage) = when (message.role) { "user" -> "You"; "system" -> "Summary"; else -> "Assistant" }
    private fun attachmentsNote(message: ChatMessage) =
        if (message.attachments.isEmpty()) "" else "Attachments: " + message.attachments.joinToString { it.name }

    fun markdown(title: String, messages: List<ChatMessage>): String = buildString {
        append("# ").append(title).append("\n")
        for (message in messages) {
            append("\n## ").append(who(message)).append("\n\n").append(message.content).append("\n")
            val note = attachmentsNote(message)
            if (note.isNotEmpty()) append("\n").append(note).append("\n")
        }
    }

    fun plainText(title: String, messages: List<ChatMessage>): String = buildString {
        append(title).append("\n")
        for (message in messages) {
            append("\n").append(who(message)).append(":\n").append(message.content).append("\n")
            val note = attachmentsNote(message)
            if (note.isNotEmpty()) append(note).append("\n")
        }
    }

    fun html(title: String, messages: List<ChatMessage>): String = buildString {
        append("<!DOCTYPE html>\n<html lang=\"en\">\n<head><meta charset=\"utf-8\"><title>").append(escape(title)).append("</title></head>\n<body>\n")
        append("<h1>").append(escape(title)).append("</h1>\n")
        for (message in messages) {
            append("<h2>").append(who(message)).append("</h2>\n")
            append(bodyHtml(message.content))
            val note = attachmentsNote(message)
            if (note.isNotEmpty()) append("<p>").append(escape(note)).append("</p>\n")
        }
        append("</body>\n</html>\n")
    }

    /** Fenced code blocks become <pre><code>; other text becomes <p> paragraphs split on blank lines. */
    private fun bodyHtml(content: String): String {
        val out = StringBuilder()
        val code = Regex("```[^\\n]*\\n([\\s\\S]*?)```")
        var last = 0
        fun paragraphs(text: String) {
            for (paragraph in text.split(Regex("\\n\\s*\\n"))) {
                val trimmed = paragraph.trim()
                if (trimmed.isNotEmpty()) out.append("<p>").append(escape(trimmed).replace("\n", "<br>\n")).append("</p>\n")
            }
        }
        for (match in code.findAll(content)) {
            paragraphs(content.substring(last, match.range.first))
            out.append("<pre><code>").append(escape(match.groupValues[1].trimEnd('\n'))).append("</code></pre>\n")
            last = match.range.last + 1
        }
        paragraphs(content.substring(last))
        return out.toString()
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
