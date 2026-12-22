package org.blindpilot.android

import android.content.Context
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.TextView

internal val speechEvents = linkedMapOf("sent" to "Sent message", "working" to "Working", "thinking" to "Thinking",
    "tool" to "Tool and agent activity", "complete" to "Completion", "error" to "Error", "stop" to "Stopped",
    "question" to "Question", "other" to "Other status")
internal val soundNames = listOf("Silent", "Beep", "Double beep", "Confirmation", "Warning", "Prompt")
internal val tonesByIndex = listOf(-1, ToneGenerator.TONE_PROP_BEEP, ToneGenerator.TONE_PROP_BEEP2,
    ToneGenerator.TONE_PROP_ACK, ToneGenerator.TONE_PROP_NACK, ToneGenerator.TONE_PROP_PROMPT)
internal val defaultSounds = linkedMapOf("sent" to 1, "complete" to 3, "error" to 4, "working" to 1,
    "thinking" to 0, "tool" to 0, "stop" to 0, "question" to 0)

internal fun statusEvent(text: String) = when {
    text.startsWith("Sent:") -> "sent"
    text.endsWith("Response complete") -> "complete"
    text.startsWith("Error:") || text.contains(": Error:") -> "error"
    text.endsWith("Stopped") -> "stop"
    text == "Thinking" -> "thinking"
    text == "Working" -> "working"
    text == "Your answer is needed" -> "question"
    else -> "other"
}

/** Read only new text, without splitting UTF-16 pairs or replaying previous chats. */
internal class ReplyCursor {
    private var id = -1L
    private var offset = 0
    fun next(row: Long, text: String, done: Boolean): String {
        if (row != id || text.length < offset) { id = row; offset = 0 }
        if (offset == text.length) return ""
        var end = minOf(text.length, offset + 400)
        if (text[end - 1].isHighSurrogate()) end--
        if (!done && end == text.length && !text.last().isWhitespace() && end - offset < 400) {
            val boundary = text.substring(offset, end).indexOfLast { it.isWhitespace() }
            if (boundary < 0) return ""
            end = offset + boundary + 1
        }
        return text.substring(offset, end).trim().also { offset = end }
    }
    fun more(text: String) = offset < text.length
}

internal class Feedback(private val view: TextView) {
    private val prefs = view.context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending = ""
    private var generation = 0
    private var last = ""
    private var cursor = ReplyCursor()
    private var pump: Runnable? = null
    private var chat = ""
    fun reset() {
        generation++
        pump?.let { view.removeCallbacks(it) }
        pump = null
        cursor = ReplyCursor()
        currentText = ""
        pending = ""
        last = ""
        engine?.shutdown()
        engine = null
        ready = false
    }
    fun select(id: String) {
        if (chat != id) { reset(); chat = id }
    }
    fun repeat(status: String) = speak(last.ifEmpty { status })
    fun status(text: String, event: String) {
        if (prefs.getBoolean("speak_$event", true)) speak(text)
        else display(text, false)
    }
    private fun display(text: String, live: Boolean) {
        view.accessibilityLiveRegion = if (live) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        if (view.text.toString() == text) view.text = ""
        view.text = text
    }
    fun speak(text: String, append: Boolean = false) {
        if (text.isBlank()) return
        last = text
        val mode = prefs.getInt("speech_mode", 0)
        display(text, mode == 0)
        if (mode != 1) return
        if (ready) {
            if (engine?.speak(text.take(2000), if (append) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH, null, "chat") != TextToSpeech.SUCCESS)
                display(text, true)
            return
        }
        pending = text
        if (engine != null) return
        val token = generation
        engine = TextToSpeech(view.context.applicationContext) { result ->
            view.post {
                if (token != generation) return@post
                ready = result == TextToSpeech.SUCCESS
                if (ready) speak(pending) else {
                    prefs.edit().putInt("speech_mode", 0).apply()
                    display("System speech unavailable. Using screen reader. $pending", true)
                }
            }
        }
    }
    private var silencedId = -1L
    fun stop() {
        silencedId = currentId
        reset()
    }
    private var currentId = -1L
    private var currentText = ""
    private var completed = false
    fun stream(id: Long, text: String, done: Boolean) {
        if (id == silencedId) return
        if (id != currentId) {
            pump?.let { view.removeCallbacks(it) }
            pump = null
        }
        currentId = id
        currentText = text
        completed = done
        if (pump != null) return
        val task = object : Runnable {
            override fun run() {
                val part = cursor.next(currentId, currentText, completed)
                if (part.isNotEmpty()) speak(part, true)
                if ((part.isNotEmpty() && !completed) || (completed && cursor.more(currentText) && part.isNotEmpty()))
                    view.postDelayed(this, (part.length * 50L).coerceAtLeast(800))
                else pump = null
            }
        }
        pump = task
        view.postDelayed(task, 100)
    }
}
