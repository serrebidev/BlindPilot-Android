package org.blindpilot.android.agent

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import org.blindpilot.android.AppTheme
import org.blindpilot.android.ChatController
import org.blindpilot.android.Feedback
import org.blindpilot.android.actions.TaskService
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.Cancellation

/** Turns raw terminal output into plain lines: colors and cursor movement go, overwritten text is replaced. */
class TerminalText(private val limit: Int = 2000) {
    val lines = mutableListOf("")
    /** Counts every finished line, also those dropped from the start. */
    var finished = 0L; private set
    private var column = 0
    private var held = ""

    fun append(chunk: String) {
        val text = held + chunk
        held = ""
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == ESCAPE) {
                val end = sequenceEnd(text, i)
                if (end < 0) { held = text.substring(i).take(4096); return }
                if (text.startsWith("$ESCAPE[", i)) control(text[end], text.substring(i + 2, end))
                i = end + 1
                continue
            }
            when {
                c == '\n' -> { lines += ""; column = 0; finished++; if (lines.size > limit) lines.removeAt(0) }
                c == '\r' -> column = 0
                c == '\b' -> if (column > 0) column--
                c == '\t' -> repeat(8 - column % 8) { put(' ') }
                c >= ' ' && c != '\u007f' -> put(c)
            }
            i++
        }
    }
    private fun put(c: Char) {
        val line = lines.last()
        lines[lines.lastIndex] = if (column < line.length) line.replaceRange(column, column + 1, c.toString()) else line.padEnd(column) + c
        column++
    }
    private fun control(command: Char, parameters: String) {
        val number = parameters.toIntOrNull() ?: 0
        when (command) {
            'K' -> lines[lines.lastIndex] = when (number) { 0 -> lines.last().take(column); 1 -> " ".repeat(minOf(column, lines.last().length)) + lines.last().drop(column); else -> "" }
            'G' -> column = (number - 1).coerceIn(0, 500)
            'C' -> column = (column + maxOf(number, 1)).coerceAtMost(500)
            'D' -> column = (column - maxOf(number, 1)).coerceAtLeast(0)
        }
    }
    /** The index of the last character of the escape sequence at [start], or -1 when the rest has not arrived. */
    private fun sequenceEnd(text: String, start: Int): Int {
        val kind = text.getOrNull(start + 1) ?: return -1
        if (kind == '[') { for (i in start + 2 until text.length) if (text[i] in '@'..'~') return i; return -1 }
        if (kind == ']') {
            for (i in start + 2 until text.length) { if (text[i] == '\u0007') return i; if (text[i] == ESCAPE && i + 1 < text.length) return i + 1 }
            return if (text.length - start > 4096) text.lastIndex else -1
        }
        return if (kind in "()#%") (start + 2).takeIf { it < text.length } ?: -1 else start + 1
    }
    private companion object { const val ESCAPE = '\u001b' }
}

/** A shell on the agent's computer or in this device's Linux folder: a list of output lines and a field for the next command. */
class TerminalActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val cancellation = Cancellation()
    private val text = TerminalText()
    private val controller by lazy { ChatController.get(this) }
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var command: EditText
    private lateinit var shown: ArrayAdapter<String>
    private val feedback by lazy { Feedback(status) }
    @Volatile private var terminal: AgentTerminal? = null
    private var ended = false
    /** The first line not spoken yet, counted like [TerminalText.finished]. */
    private var unspoken = 0L
    /** The last command, whose echo is not read back. */
    private var sent = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.apply(this)
        title = "Terminal"
        setContentView(layout())
        val account = controller.store.accounts().find { it.id == intent.getStringExtra(EXTRA_ACCOUNT) }?.let { it.copy(provider = if (it.isOpenCode) it.provider else Account.LOCAL_AGENT) }
        if (account == null) return finish()
        feedback.speak("Opening the terminal")
        controller.terminals.incrementAndGet()
        TaskService.start(this, cancellation)
        cancellation.onCancel { main.post { finish() } }
        controller.executor.execute {
            val opened = try {
                controller.agent(account, cancellation).terminal(account, cancellation, { output -> main.post { text.append(output); show() } }) { reason -> main.post { end(reason) } }
            } catch (e: Exception) { main.post { end(ChatController.safeError(e)) }; return@execute }
            terminal = opened
            if (cancellation.cancelled) opened.close() else main.post { feedback.speak("Terminal ready"); command.requestFocus() }
        }
    }
    override fun onDestroy() {
        cancellation.cancel()
        main.removeCallbacksAndMessages(null)
        terminal?.close()
        feedback.reset()
        TaskService.stop(this, cancellation)
        if (controller.terminals.get() > 0) controller.terminals.decrementAndGet()
        controller.idleAgent()
        super.onDestroy()
    }

    private fun layout(): View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } }
        status = TextView(this)
        shown = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        list = ListView(this).apply { contentDescription = "Terminal output"; adapter = shown; transcriptMode = ListView.TRANSCRIPT_MODE_NORMAL
            setOnItemClickListener { _, _, position, _ -> copy(shown.getItem(position).orEmpty(), "Line copied") } }
        command = EditText(this).apply {
            id = View.generateViewId(); isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEND
            // Commands must arrive as typed, without corrections.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setOnEditorActionListener { _, _, _ -> enter(); true }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            fitsSystemWindows = true
            addView(status)
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(TextView(context).apply { text = "Command or input"; labelFor = command.id })
            addView(command)
            addView(LinearLayout(context).apply {
                listOf(button("Send") { enter() }, button("Interrupt") { key("\u0003", "Interrupt sent") }, button("Keys") { keys() }, button("Copy all") { copy(text.lines.joinToString("\n"), "Output copied") })
                    .forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
            })
        }
    }
    private fun enter() {
        val open = terminal ?: return feedback.speak(if (ended) "The shell ended. Go back and open a new terminal." else "The terminal is not ready yet.")
        if (open.send(command.text.toString() + "\r")) { sent = command.text.toString().trim(); command.setText("") } else feedback.speak("Not sent. The connection is closed.")
    }
    private fun key(value: String, said: String) = feedback.speak(if (terminal?.send(value) == true) said else "Not sent. The terminal is not open.")
    private fun keys() {
        val keys = listOf("Tab" to "\t", "Escape" to "\u001b", "Arrow up" to "\u001b[A", "Arrow down" to "\u001b[B", "Arrow left" to "\u001b[D", "Arrow right" to "\u001b[C", "Control D, end of input" to "\u0004", "Control Z, suspend" to "\u001a")
        AlertDialog.Builder(this).setTitle("Send a key").setItems(keys.map { it.first }.toTypedArray()) { _, i -> key(command.text.toString().also { command.setText("") } + keys[i].second, "${keys[i].first.substringBefore(',')} sent") }
            .setNegativeButton("Cancel", null).show()
    }
    private fun copy(value: String, said: String) { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Terminal", value)); feedback.speak(said) }

    private var refreshing = false
    private val refresh = Runnable {
        refreshing = false
        val lines = text.lines.filter { it.isNotBlank() }
        shown.setNotifyOnChange(false); shown.clear(); shown.addAll(lines); shown.notifyDataSetChanged()
    }
    /** Output is spoken once it pauses, never while it streams. */
    private val speak = Runnable { feedback.speak(unread()) }
    private fun unread(): String {
        val first = text.finished - (text.lines.size - 1)
        val fresh = text.lines.drop((unspoken - first).coerceAtLeast(0).toInt()).filter { it.isNotBlank() && (sent.isBlank() || !it.trimEnd().endsWith(sent)) }
        unspoken = text.finished
        val words = fresh.joinToString("\n")
        return if (words.length <= SPOKEN) words else "${fresh.size} new lines, ending with: ${fresh.takeLast(2).joinToString("\n").takeLast(SPOKEN)}"
    }
    private fun show() {
        if (!refreshing) { refreshing = true; main.postDelayed(refresh, 150) }
        main.removeCallbacks(speak); main.postDelayed(speak, 800)
    }
    private fun end(reason: String) { if (ended) return; ended = true; terminal?.close(); terminal = null; main.removeCallbacks(speak); feedback.speak("${unread()}\n$reason".trim()) }

    companion object {
        const val EXTRA_ACCOUNT = "account"
        private const val SPOKEN = 400
    }
}
