package org.blindpilot.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.util.Linkify
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import org.blindpilot.android.actions.DeviceAccessibilityService
import org.blindpilot.android.agent.AgentMenu
import org.blindpilot.android.backends.CloudBackend
import org.blindpilot.android.backends.HermesBackend
import org.blindpilot.android.backends.ProviderCatalog
import org.blindpilot.android.backends.PullRequest
import org.blindpilot.android.core.*
import org.blindpilot.android.backends.UsageReport
import org.blindpilot.android.data.AutoArchiveMode
import org.blindpilot.android.data.Conversation
import org.blindpilot.android.data.MessageRow
import org.blindpilot.android.local.ModelCatalog
import org.blindpilot.android.local.ModelManager
import org.blindpilot.android.schedule.ScheduleActivity
import java.io.File
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {
    internal lateinit var controller: ChatController
    internal val store get() = controller.store
    internal val prefs get() = controller.preferences
    private val agentMenu by lazy { AgentMenu(this) }
    private val models by lazy { ModelManager(this) }
    private val catalog by lazy { ModelCatalog() }
    private lateinit var heading: TextView
    private val feedback by lazy { Feedback(statusView) }
    private var previousStatus = ""
    private lateinit var statusView: TextView
    private lateinit var accountButton: Button
    private lateinit var profileButton: Button
    private lateinit var modelButton: Button
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var messagesList: ListView
    private lateinit var attachmentsView: TextView
    private val pending get() = attachmentsByChat.getOrPut(conversationId) { mutableListOf() }
    private lateinit var composer: EditText
    private lateinit var deviceActions: CheckBox
    private var rows = listOf<MessageRow>()
    /** [rows] plus the transient Thinking and tool rows; list positions index this. */
    private var shown = listOf<MessageRow>()
    private var accounts = listOf<Account>()
    private var seenRevision = -1
    private val listener: () -> Unit = { refresh() }
    internal var conversationId: String
        get() = prefs.getString("conversation", "").orEmpty()
        set(value) { prefs.edit().putString("conversation", value).apply() }
    /** Chats kept at hand, in order, like desktop Chat tabs. Deleted conversations drop out. */
    private var openChats: List<String>
        get() {
            val existing = store.conversations().map { it.id }.toSet()
            return prefs.getString("open_chats", "").orEmpty().split(',').filter { it in existing }
        }
        set(value) { prefs.edit().putString("open_chats", value.distinct().joinToString(",")).apply() }
    private fun keepOpen(id: String) { if (id.isNotEmpty() && id !in openChats) openChats = openChats + id }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The theme must be set before the content view is built.
        AppTheme.apply(this)
        super.onCreate(savedInstanceState)
        controller = ChatController.get(this)
        setContentView(layout())
        composer.setText(store.conversation(conversationId)?.draft.orEmpty())
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("asked_notifications", false)) {
            prefs.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        keepOpen(conversationId)
        openFromIntent(intent)
        if (savedInstanceState == null && pref(ChatController.PREF_CHECK_UPDATES)) checkForUpdates(quiet = true)
    }

    override fun onResume() { super.onResume(); controller.foreground = true; controller.listen(listener); reloadAccounts(); refresh() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); openFromIntent(intent) }
    override fun onPause() {
        feedback.reset()
        controller.unlisten(listener)
        controller.foreground = false
        if (conversationId.isNotEmpty()) store.setDraft(conversationId, composer.text.toString())
        super.onPause()
    }

    // Layout

    private fun layout(): View {
        val pad = dp(12)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); fitsSystemWindows = true }
        heading = TextView(this).apply { textSize = scaledTextSize(22f); isAccessibilityHeading = true }
        root.addView(heading)
        root.addView(row(button("Conversations") { showConversations() }, button("Open chats") { showOpenChats() }, button("New chat") { newChat() }, button("Menu") { showMenu() }))
        accountButton = button("Account") { chooseAccount() }
        profileButton = button("Profile") { chooseProfile() }
        modelButton = button("Model") { chooseModel() }
        root.addView(row(accountButton, profileButton, modelButton))
        adapter = actionAdapter(mutableListOf(), ::messageActions)
        val empty = TextView(this).apply { text = "No messages yet. Write a message below."; setPadding(0, pad, 0, pad) }
        val list = ListView(this).apply {
            contentDescription = "Messages"
            adapter = this@MainActivity.adapter
            emptyView = empty
            setOnItemClickListener { _, _, position, _ -> openMessage(position) }
            setOnItemLongClickListener { _, _, position, _ -> actionMenu(messageActions(position)); true }
        }
        messagesList = list
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(empty)
        statusView = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; setPadding(0, dp(4), 0, dp(4)) }
        root.addView(statusView)
        attachmentsView = TextView(this)
        root.addView(attachmentsView)
        root.addView(row(button("Attach file") { attachmentOptions() }, button("Remove attachments") { removeAttachments() }, button("Prompts") { showPrompts() }))
        composer = EditText(this).apply {
            hint = "Message"; minLines = 2; maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            // Intercepted here, before the editor inserts a newline: Control+Enter always sends, and a plain
            // Enter sends too when that preference is on. Shift+Enter always falls through to a newline.
            setOnKeyListener { _, keyCode, event ->
                if ((keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) || event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when {
                    event.isCtrlPressed -> { if (keyCode == KeyEvent.KEYCODE_ENTER && event.repeatCount == 0) send(); true }
                    event.isShiftPressed -> false
                    prefs.getBoolean(ChatController.PREF_ENTER_TO_SEND, false) -> { if (event.repeatCount == 0) send(); true }
                    else -> false
                }
            }
        }
        root.addView(labeled("Message", composer))
        root.addView(row(button("Dictate") { dictate() }.apply { contentDescription = "Dictate message" }))
        deviceActions = CheckBox(this).apply { text = "Let the model operate this device" }
        root.addView(deviceActions)
        root.addView(row(button("Send") { send() }, button("Save as prompt and send") { savePromptAndSend() }, button("Stop") { stop() }))
        return root
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }
    internal fun labeled(label: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (field.id == View.NO_ID) field.id = View.generateViewId()
        addView(TextView(context).apply { text = label; labelFor = field.id })
        addView(field)
    }
    internal fun input(value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply { setText(value); inputType = type }
    private fun spinner(options: List<String>, selected: String) = Spinner(this).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options)
        setSelection(options.indexOf(selected).coerceAtLeast(0))
    }

    // State

    internal fun reloadAccounts() { accounts = store.accounts() }
    private fun conversation() = store.conversation(conversationId)
    internal fun currentAccount(): Account? {
        val id = conversation()?.accountId ?: prefs.getString("account", "")
        val account = accounts.find { it.id == id } ?: return accounts.firstOrNull()
        val settings = if (conversationId.isEmpty()) null else store.chatProfile(conversationId)
        return if (settings != null && settings.accountId == account.id && settings.model.isNotBlank()) account.copy(model = settings.model) else account
    }
    internal fun currentProfile(): Profile {
        if (conversationId.isNotEmpty()) store.chatProfile(conversationId)?.let { return it }
        val all = store.profiles()
        val id = conversation()?.profileId ?: prefs.getString("profile", "")
        return all.find { it.id == id } ?: all.first()
    }
    internal fun say(message: String) = controller.updateStatus(message)
    internal fun ui(block: () -> Unit) = runOnUiThread { if (!isDestroyed) block() }
    internal fun task(label: String, operation: (Cancellation) -> String) {
        try { controller.beginOperation(label, operation) } catch (e: IllegalStateException) { say(e.message ?: "Another task is running.") }
    }

    private fun refresh() {
        if (controller.revision != seenRevision) { seenRevision = controller.revision; reloadAccounts() }
        val conversation = conversation()
        if (conversation == null && conversationId.isNotEmpty()) conversationId = ""
        heading.text = conversation?.title ?: "New conversation"
        val account = currentAccount()
        accountButton.text = "Account: ${account?.name ?: "none"}"
        modelButton.text = "Model: ${account?.let { modelName(it) }?.ifBlank { null } ?: "not chosen"}"
        profileButton.text = "Profile: ${currentProfile().name}"
        controller.viewing = conversationId
        feedback.select(conversationId)
        val status = controller.status
        if (previousStatus != status) {
            previousStatus = status
            if (statusEvent(status) in setOf("stop", "error")) feedback.reset()
            feedback.status(status, if (status == controller.toolStatus) "tool" else statusEvent(status))
        }
        // Queued messages follow the answer in progress and must not hide it.
        val previousResponse = rows.lastOrNull { it.state != "queued" }
        val latest = if (conversation == null) emptyList() else store.rows(conversation.id)
        val thinking = conversation?.let { controller.thinking(it.id) }
        val activity = conversation?.let { controller.activities(it.id) }
        // Transient rows of the latest response, before it: the Thinking row, then one row per tool or subagent.
        fun extras(response: MessageRow): List<MessageRow> {
            val extra = mutableListOf<MessageRow>()
            if (thinking != null && thinking.first == response.id)
                extra += MessageRow(THINKING_ROW, ChatMessage("thinking", thinking.second), if (response.state == "streaming") "streaming" else "complete")
            if (activity != null && activity.first == response.id) activity.second.forEachIndexed { index, tool ->
                extra += MessageRow(ACTIVITY_ROW_FIRST - index,
                    ChatMessage(if (tool.subagent) "subagent" else "tool", tool.name + if (tool.summary.isBlank()) "" else "\n" + tool.summary),
                    if (tool.state == ActivityState.RUNNING) "running" else "done")
            }
            return extra
        }
        val display = latest.flatMap { row -> extras(row) + row }
        if (latest != rows || display != shown) {
            rows = latest
            shown = display
            val labels = shown.map(::summary)
            if (adapter.count != labels.size || labels.indices.any { adapter.getItem(it) != labels[it] }) {
                adapter.setNotifyOnChange(false)
                adapter.clear()
                adapter.addAll(labels)
                adapter.notifyDataSetChanged()
            }
            val answered = latest.filter { it.state != "queued" }
            val last = answered.lastOrNull()
            if (last != null && last.message.role == "assistant" && controller.foreground) {
                val finished = last.state == "complete" && (previousResponse?.state == "streaming" && previousResponse.id == last.id ||
                    previousResponse?.message?.role == "user" && previousResponse.id < last.id && answered.getOrNull(answered.lastIndex - 1)?.id == previousResponse.id)
                if (voice && last.state != "streaming") {
                    if (finished) speakAndListen(last.message.content) else if (previousResponse?.id == last.id && previousResponse.state == "streaming") endVoice("Voice conversation ended.")
                } else if (prefs.getBoolean("live_$conversationId", prefs.getBoolean("live", false))) {
                    if (last.state == "streaming" || finished) feedback.stream(last.id, last.message.content, finished)

                } else if (finished && prefs.getBoolean("read_reply_$conversationId", prefs.getBoolean("read_replies", false))) {
                    feedback.speak(summary(last))
                }
            }
        }
        attachmentsView.text = if (pending.isEmpty()) "No attachments" else "Attachments: " + pending.joinToString { it.name }
    }

    private fun modelName(account: Account) = if (account.provider == "local") File(account.model).name else account.model
    private fun providerLabel(id: String) = when (id) {
        "hermes" -> "Remote Hermes"; "local" -> "On-device model"; "samsung" -> "Samsung Galaxy AI"
        Account.REMOTE_AGENT -> "Coding agent on a computer (OpenCode)"; Account.LOCAL_AGENT -> "Coding agent on this device (OpenCode)"
        Account.CLAUDE_AGENT -> "Coding agent on this device (Claude Code)"; Account.CODEX_AGENT -> "Coding agent on this device (Codex)"
        else -> ProviderCatalog.find(id)?.label ?: id
    }
    private fun summary(row: MessageRow): String {
        val message = row.message
        val state = row.state
        val who = when (message.role) { "user" -> "You"; "assistant" -> "Assistant"; "system" -> "Summary"; else -> message.role }
        val note = when (state) { "streaming" -> " (writing)"; "interrupted" -> " (interrupted)"; "error" -> " (error)"; "queued" -> " (queued)"; "unsent" -> " (not sent)"; else -> "" }
        if (message.role == "thinking") {
            // Thinking runs longer than the answer; the row says how much, and opening it reads it.
            if (message.content.length > 4096) return "Thinking$note. Open to read."
            val words = message.content.split(Regex("\\s+")).count { it.isNotEmpty() }
            return "Thinking$note: $words ${if (words == 1) "word" else "words"}. Open to read."
        }
        if (message.role == "tool" || message.role == "subagent") {
            // One row per tool or subagent: name and state in the list, the full summary on opening.
            val label = if (message.role == "subagent") "Subagent" else "Tool"
            return "$label: ${message.content.lineSequence().first()}, ${if (state == "running") "running" else "done"}. Open to read."
        }
        val files = if (message.attachments.isEmpty()) "" else " Attachments: " + message.attachments.joinToString { it.name } + "."
        val text = message.content.ifBlank { "No text yet." }
        val preview = if (state == "streaming" && text.length > 400) text.take(400) + "… Open to read." else if (text.length <= 400) text else text.take(400) + "… Open to read all ${text.length} characters."
        return "$who$note: $preview$files"
    }

    // Chat

    internal fun newChat() {
        if (conversationId.isNotEmpty()) store.setDraft(conversationId, composer.text.toString())
        conversationId = ""
        composer.setText("")
        refresh()
        say("New conversation")
        composer.requestFocus()
    }

    /** [compacted] is true when this chat was just compacted, so a still long chat is sent as it is. */
    private fun send(compacted: Boolean = false) {
        val whenBusy = prefs.getString(ChatController.PREF_WHEN_BUSY, "queue")
        val busy = controller.running(conversationId)
        if (busy && whenBusy == "refuse") return say("This chat is already working. Choose Stop first, or open another chat.")
        if (busy && deviceActions.isChecked) return say("This chat is already working, and a message that operates the device cannot wait in the queue. Choose Stop first.")
        val text = composer.text.toString().trim()
        if (text.isEmpty() && pending.isEmpty()) { composer.requestFocus(); return say("Write a message first.") }
        reloadAccounts()
        val account = currentAccount() ?: return say("Add an account first: open Menu, then Accounts.")
        if (account.model.isBlank() && account.needsModel) return say("Choose a model first with the Model button.")
        val profile = currentProfile()
        feedback.reset()
        val sending = pending
        if (conversationId.isEmpty()) conversationId = store.newConversation(text.lineSequence().first().take(60).ifBlank { "Attachment" }, account.id, profile.id)
        keepOpen(conversationId)
        val history = store.rows(conversationId).filter { it.state == "complete" }.map { it.message }
        val limit = prefs.getInt(ChatController.PREF_AUTO_COMPACT, 0) * 1000L
        // Four characters are about one token; providers count exactly only after a request.
        if (limit > 0 && !compacted && !busy && !account.isAgent && account.provider != "hermes" && history.size > COMPACT_KEEP && history.sumOf { it.content.length.toLong() } / 4 > limit) {
            val source = conversationId
            compact { id ->
                if (conversationId != source) return@compact say("Compacted conversation ready. Your message is still a draft in the original.")
                store.setDraft(id, composer.text.toString())
                attachmentsByChat[id] = sending.toMutableList()
                sending.clear()
                composer.setText("")
                openConversation(id)
                // On-device models run alone, so the compact task must end first.
                fun sendWhenFree() { if (conversationId == id) { if (controller.operationRunning) composer.postDelayed(::sendWhenFree, 100) else send(compacted = true) } }
                sendWhenFree()
            }
            return
        }
        val request = ChatRequest(account, profile, history + ChatMessage("user", text, sending.toList()))
        try {
            if (busy) controller.queue(conversationId, request, interrupt = whenBusy == "interrupt")
            else controller.send(conversationId, request, deviceActions.isChecked)
        } catch (e: Exception) { return say(ChatController.safeError(e)) }
        controller.sound("sent")
        // Confirms what dictation or a paste actually sent.
        if (pref(ChatController.PREF_READ_BACK)) say((if (busy && whenBusy == "queue") "Queued: " else "Sent: ") + text.ifBlank { sending.joinToString { it.name } }.take(300))
        sending.clear()
        composer.setText("")
        store.setDraft(conversationId, "")
        refresh()
    }

    /**
     * Opens the system speech recognition UI. The recognition app handles the
     * microphone itself, so this app needs no audio permission. The result is
     * handled in [onDictationResult]: words are appended to the composer and
     * never sent; the user still chooses Send themselves.
     */
    private fun dictate() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your message")
        }
        if (intent.resolveActivity(packageManager) == null) {
            say("Dictation is not available: no speech recognition app is installed on this device.")
            return
        }
        try {
            startActivityForResult(intent, REQUEST_DICTATE)
            listening = true
        } catch (e: ActivityNotFoundException) {
            say("Dictation is not available: no speech recognition app is installed on this device.")
        }
    }

    /** Appends a finished dictation to the composer, cursor at the end, focus back in the field. Nothing is sent. */
    private fun onDictationResult(resultCode: Int, data: Intent?) {
        listening = false
        if (voice && resultCode != RESULT_OK) return endVoice("Voice conversation ended.")
        if (resultCode != RESULT_OK) return // The user backed out of the recognizer; the composer is unchanged.
        val dictated = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        val updated = Dictation.append(composer.text.toString(), dictated)
        if (updated == composer.text.toString()) {
            if (voice) endVoice("Nothing was heard. Voice conversation ended.") else say("Dictation did not add any text.")
            return
        }
        composer.setText(updated)
        composer.setSelection(updated.length)
        if (voice) {
            send()
            if (!controller.running(conversationId) && !controller.operationRunning) endVoice(controller.status)
            return
        }
        composer.requestFocus()
        say("Dictated text added to your message. Review it, then choose Send to send it.")
    }

    // Voice conversation: speak, hear the reply through Android text to speech, speak again.

    private var voice = false
    /** The speech recognizer covers this screen, so leaving it then is not leaving the app. */
    private var listening = false
    private var voiceSpeech: TextToSpeech? = null

    private fun startVoice() {
        if (voice) return endVoice("Voice conversation ended.")
        if (controller.running(conversationId)) return say("Wait for the current answer first.")
        voice = true
        dictate()
        if (!listening) voice = false
    }

    private fun endVoice(message: String) {
        voice = false
        voiceSpeech?.shutdown()
        voiceSpeech = null
        say(message)
    }

    private fun speakAndListen(reply: String) {
        val parts = reply.replace(Regex("```[\\s\\S]*?```"), " Code block. ").ifBlank { "The answer is empty." }.chunked(3500)
        val engine = voiceSpeech
        if (engine == null) {
            voiceSpeech = TextToSpeech(applicationContext) { result -> ui {
                if (voice) { if (result == TextToSpeech.SUCCESS) speakAndListen(reply) else endVoice("Android text to speech is not available. Voice conversation ended.") }
            } }
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id == "last") ui { if (voice) dictate() } }
            @Deprecated("Required by the platform class") override fun onError(id: String?) = ui { if (voice) endVoice("Speech failed. Voice conversation ended.") }
        })
        parts.forEachIndexed { i, part -> engine.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (i == parts.lastIndex) "last" else "part") }
    }

    override fun onStop() {
        super.onStop()
        if (voice && !listening) endVoice("Voice conversation ended.")
    }

    private fun stop() = when {
        voice && !controller.running(conversationId) -> endVoice("Voice conversation ended.")
        controller.running(conversationId) -> controller.stop(conversationId)
        controller.operationRunning -> controller.stop(ChatController.OPERATION)
        controller.busy -> say("Nothing is running in this chat. ${othersWorking()} Open that chat to stop it, or use Stop in the notification to end everything.")
        else -> say("Nothing is running.")
    }
    private fun othersWorking(): String {
        val count = (controller.runningChats() - conversationId).size
        return if (count == 1) "1 other chat is working." else "$count other chats are working."
    }

    private fun savePromptAndSend() {
        val text = composer.text.toString().trim()
        if (text.isEmpty() && pending.isEmpty()) { composer.requestFocus(); return say("Write a message first.") }
        if (text.isEmpty()) return send()
        textPrompt("Prompt title", text.lineSequence().first().take(60)) { title -> store.savePrompt(title, text); say("Prompt saved"); send() }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.isCtrlPressed) when (keyCode) {
            KeyEvent.KEYCODE_ENTER -> { send(); return true }
            KeyEvent.KEYCODE_SPACE -> { if (event.repeatCount == 0) { if (controller.running(conversationId)) stop() else send() }; return true }
            KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_T -> { newChat(); return true }
            KeyEvent.KEYCODE_W -> { closeChat(); return true }
            KeyEvent.KEYCODE_L -> { showConversations(); return true }
            KeyEvent.KEYCODE_M -> { showMenu(); return true }
            KeyEvent.KEYCODE_R -> { if (event.isShiftPressed) repeatAnnouncement() else jumpToLatest(); return true }
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && (controller.running(conversationId) || controller.operationRunning)) { stop(); return true }
        // Fallback for a plain Enter that reaches the activity with the composer focused (the composer's own
        // key listener normally handles it first). Shift+Enter keeps inserting a newline.
        if ((keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) && !event.isShiftPressed &&
            ::composer.isInitialized && composer.hasFocus() && prefs.getBoolean(ChatController.PREF_ENTER_TO_SEND, false)) { send(); return true }
        return super.onKeyDown(keyCode, event)
    }

    // Caught before views see it: focus navigation would otherwise take Tab.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_TAB && event.isCtrlPressed) {
            if (event.action == KeyEvent.ACTION_DOWN) cycleChat(if (event.isShiftPressed) -1 else 1)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openMessage(position: Int) {
        val message = shown.getOrNull(position)?.message ?: return
        val body = TextView(this).apply {
            text = message.content; setTextIsSelectable(true); textSize = scaledTextSize(18f); setPadding(dp(16), dp(8), dp(16), dp(8))
            Linkify.addLinks(this, Linkify.WEB_URLS)
        }
        val links = linksIn(message.content)
        val code = codeIn(message.content)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (links.isNotEmpty()) box.addView(button("Links (${links.size})") { pick("Links", links) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(links[it]))) } })
        if (code.isNotEmpty()) box.addView(button("Code blocks (${code.size})") { pick("Code blocks", code.mapIndexed { i, c -> "Block ${i + 1}: " + c.lineSequence().first().take(80) }) { copy(code[it], "Code block") } })
        box.addView(body)
        AlertDialog.Builder(this).setTitle(when (message.role) { "user" -> "Your message"; "thinking" -> "Thinking"; "tool" -> "Tool"; "subagent" -> "Subagent"; "system" -> "Summary"; else -> "Assistant message" })
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copy(message.content, "Message") }
            .setNegativeButton("Share") { _, _ -> share(message.content) }
            .show()
    }

    private fun copy(text: String, label: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        say("$label copied")
    }

    // Item actions: TalkBack lists these in its actions menu; long press shows the same list.

    private fun actionAdapter(items: MutableList<String>, actions: (Int) -> List<Pair<String, () -> Unit>>) =
        object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = super.getView(position, convertView, parent).apply {
                // simple_list_item_1 does not scale its text, so scale the row here. The row's own
                // unscaled size is kept in its tag: recycled rows already carry the scaled size,
                // and the platform default must not be compounded on every bind.
                if (this is TextView) {
                    val base = getTag(R.id.text_size_base) as? Float
                        ?: textSize.also { setTag(R.id.text_size_base, it) }
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, base * textSizeMultiplier())
                }
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        actions(position).take(ACTION_IDS.size).forEachIndexed { i, (label, _) -> info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_IDS[i], label)) }
                        // This delegate replaces the list's own, which would report the click.
                        if ((parent as? ListView)?.onItemClickListener != null) { info.isClickable = true; info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) }
                    }
                    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                        if (action == AccessibilityNodeInfo.ACTION_CLICK && parent is ListView) return parent.performItemClick(host, position, getItemId(position))
                        val chosen = actions(position).getOrNull(ACTION_IDS.indexOf(action)) ?: return super.performAccessibilityAction(host, action, args)
                        chosen.second()
                        return true
                    }
                }
            }
        }

    private fun actionMenu(actions: List<Pair<String, () -> Unit>>) {
        if (actions.isNotEmpty()) pick("Actions", actions.map { it.first }) { actions[it].second() }
    }

    private fun messageActions(position: Int): List<Pair<String, () -> Unit>> {
        val row = shown.getOrNull(position) ?: return emptyList()
        val text = row.message.content
        val actions = mutableListOf<Pair<String, () -> Unit>>("Read all" to { openMessage(position) }, "Copy" to { copy(text, "Message") })
        if (row.state == "streaming" || row.message.role in setOf("thinking", "tool", "subagent")) return actions
        actions += "Quote in new message" to { quoteInComposer(text) }
        if (row.message.role == "assistant") {
            actions += "Regenerate" to { regenerate(row) }
            actions += "Retry from here" to { rows.lastOrNull { it.id < row.id && it.message.role == "user" }?.let(::retryFrom) ?: say("There is no message of yours before this response.") }
            actions += "Edit" to { editMessage(row, resend = false) }
        } else {
            actions += "Edit and resend" to { editMessage(row, resend = true) }
            actions += "Edit" to { editMessage(row, resend = false) }
            actions += "Resend" to { answer(row) }
            actions += "Retry from here" to { retryFrom(row) }
            actions += "Save as prompt" to { textPrompt("Prompt title", text.lineSequence().first().take(60)) { store.savePrompt(it, text); say("Prompt saved") } }
        }
        actions += "New chat from here" to { branch(row) }
        actions += "Ask aside" to { askAside(row) }
        actions += "Share" to { share(text) }
        val links = linksIn(text)
        if (links.isNotEmpty()) actions += "Links" to { pick("Links", links) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(links[it]))) } }
        PullRequest.LINK.find(text)?.let { match -> actions += "Pull request status" to {
            task("Asking GitHub") { cancel -> val report = PullRequest().report(match.value, cancel); ui { readText("Pull request", report) }; "Pull request status ready" }
        } }
        val code = codeIn(text)
        if (code.isNotEmpty()) actions += "Copy code block" to { pick("Code blocks", code.mapIndexed { i, c -> "Block ${i + 1}: " + c.lineSequence().first().take(80) }) { copy(code[it], "Code block") } }
        actions += "Details" to {
            val details = listOf(row.state, "Characters: ${text.length}", store.responseDetails(row.id),
                if (row.state == "error") text else "").filter { it.isNotBlank() }
            AlertDialog.Builder(this).setTitle("Message details").setMessage(details.joinToString("\n")).setPositiveButton("Close", null).show()
        }
        actions += "Delete from here" to { deleteFrom(row) }
        actions += "Delete" to { confirm("Delete this message?") { store.deleteMessage(row.id); refresh(); say("Message deleted") } }
        return actions
    }

    /**
     * Puts [text] in the composer as a plain editable quote: every line prefixed with "> ", then a blank
     * line ready for the reply. No quote chip or separate quote state; the composer text is all there is.
     */
    private fun quoteInComposer(text: String) {
        if (text.isBlank()) return say("This message has no text to quote.")
        val quoted = text.lineSequence().joinToString("\n") { "> $it" }
        composer.setText(quoted + "\n\n")
        composer.setSelection(composer.text.length)
        composer.requestFocus()
        say("Quote is in the composer. Add your reply after it and choose Send.")
    }

    private fun share(text: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share message"))
    private fun codeIn(text: String) = Regex("```[^\\n]*\\n([\\s\\S]*?)```").findAll(text).map { it.groupValues[1] }.toList()

    /** Copies history up to and including [row] into a new conversation, leaving the original untouched. */
    private fun branch(row: MessageRow) {
        val source = conversation() ?: return
        val id = store.newConversation("${source.title} (branch)", source.accountId, source.profileId)
        rows.filter { it.id <= row.id && it.state != "queued" }.forEach { store.addMessage(id, it.message, it.state) }
        openConversation(id)
    }

    private fun linksIn(text: String) = Regex("https?://[^\\s)>\\]\"']+").findAll(text).map { it.value }.distinct().toList()

    /** (link text, address) pairs: markdown links keep their text; bare addresses use the address as text. */
    private fun linksWithText(text: String): List<Pair<String, String>> {
        val found = mutableListOf<Pair<String, String>>()
        val markdown = Regex("\\[([^\\]]+)\\]\\((https?://[^)\\s]+)\\)")
        val marked = markdown.findAll(text).map { it.range }.toList()
        markdown.findAll(text).forEach { found += it.groupValues[1] to it.groupValues[2] }
        Regex("https?://[^\\s)>\\]\"']+").findAll(text).forEach { match ->
            if (marked.none { match.range.first in it }) found += match.value to match.value
        }
        return found.distinctBy { it.second }
    }

    /** New conversation with the history before [user], and [user]'s text and attachments back in the composer. Nothing is sent. */
    private fun retryFrom(user: MessageRow) {
        val source = conversation() ?: return
        val id = store.newConversation("${source.title} (retry)", source.accountId, source.profileId)
        rows.filter { it.id < user.id }.forEach { store.addMessage(id, it.message, it.state) }
        openConversation(id)
        pending.clear()
        pending.addAll(user.message.attachments)
        refresh()
        composer.setText(user.message.content)
        composer.setSelection(composer.text.length)
        composer.requestFocus()
        say("Retry ready: your message is in the composer with the earlier history kept. Choose Send when ready.")
    }

    private fun deleteFrom(row: MessageRow) {
        val id = conversationId
        if (controller.running(id)) return say("Stop the response first.")
        val count = rows.count { it.id >= row.id }
        confirm("Delete this message and all later messages ($count in total)? This cannot be undone.") {
            if (conversationId != id || controller.running(id) || rows.count { it.id >= row.id } != count) {
                say("Conversation changed. Nothing deleted.")
            } else {
                val removed = store.deleteFrom(id, row.id)
                refresh()
                say("Deleted $removed messages.")
            }
        }
    }

    private fun browseMessages() {
        val groups = listOf("Your messages", "Responses", "Errors", "Thinking", "Tools and subagents")
        pick("Browse messages", groups) { group ->
            val matches = shown.filter {
                when (group) {
                    0 -> it.message.role == "user"
                    1 -> it.message.role == "assistant"
                    2 -> it.state == "error"
                    3 -> it.message.role == "thinking"
                    else -> it.message.role == "tool" || it.message.role == "subagent"
                }
            }
            if (matches.isEmpty()) say("No matches in this conversation.")
            else pick(groups[group], matches.map(::summary)) { index ->
                val position = shown.indexOfFirst { it.id == matches[index].id }
                if (position >= 0) {
                    messagesList.requestFocus()
                    messagesList.setSelection(position)
                    openMessage(position)
                }
            }
        }
    }

    private fun responseSpeech() {
        val id = conversationId
        if (id.isEmpty()) return say("Open a conversation first.")
        pick("Response speech", listOf("Use Preferences", "Completed preview", "Off", "Read live")) { choice ->
            prefs.edit().apply {
                if (choice == 0) { remove("read_reply_$id"); remove("live_$id") }
                else { putBoolean("read_reply_$id", choice == 1); putBoolean("live_$id", choice == 3) }
            }.apply()
            feedback.reset()
            say("Response speech updated for this conversation.")
        }
    }

    private fun jumpToLatest() {
        val index = shown.indexOfLast { it.message.role == "assistant" }
        if (index < 0) return say("No responses yet in this conversation.")
        messagesList.requestFocus()
        messagesList.setSelection(index)
        say(summary(shown[index]))
    }

    private fun repeatAnnouncement() = feedback.repeat(controller.status)

    private fun speechSettings() {
        val modes = listOf("Screen reader", "Android text to speech", "Silent")
        val mode = spinner(modes, modes.getOrElse(prefs.getInt("speech_mode", 0)) { modes.first() })
        val live = CheckBox(this).apply { text = "Read replies live instead of completed previews"; isChecked = prefs.getBoolean("live", false) }
        val checks = speechEvents.map { (key, name) -> CheckBox(this).apply {
            text = "Announce $name"; isChecked = prefs.getBoolean("speak_$key", true)
        } }
        form("Speech output and events", listOf(labeled("Speech output", mode), live) + checks) {
            prefs.edit().apply {
                putInt("speech_mode", mode.selectedItemPosition)
                putBoolean("live", live.isChecked)
                speechEvents.keys.forEachIndexed { i, key -> putBoolean("speak_$key", checks[i].isChecked) }
            }.apply()
            feedback.reset()
            say("Speech preferences saved")
            null
        }
    }

    private fun soundPacks() {
        val active = prefs.getInt("sound_pack", 0)
        pick("Edit sound pack", (0..2).map { "Pack ${it+1}" + if (it == active) ", active" else "" }) { pack ->
            val fields = mutableListOf<View>()
            val choices = defaultSounds.map { (event, default) ->
                val selected = prefs.getInt("tone_${pack}_$event", default)
                val choice = spinner(soundNames, soundNames.getOrElse(selected) { soundNames.first() })
                val label = speechEvents.getValue(event)
                fields.add(labeled(label, choice))
                fields.add(button("Preview $label") { controller.sound(event, preview = choice.selectedItemPosition) })
                choice
            }
            form("Save and activate pack ${pack+1}", fields) {
                prefs.edit().apply {
                    putInt("sound_pack", pack)
                    defaultSounds.keys.forEachIndexed { i, event ->
                        putInt("tone_${pack}_$event", choices[i].selectedItemPosition)
                    }
                }.apply()
                say("Sound pack ${pack+1} selected. Enable event sounds or the working sound in Preferences.")
                null
            }
        }
    }

    internal fun readText(title: String, text: String) {
        val body = TextView(this).apply {
            this.text = text; setTextIsSelectable(true); textSize = scaledTextSize(18f); setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copy(text, title) }
            .show()
    }

    private fun browseCode() {
        if (conversationId.isEmpty()) return say("Open a conversation first.")
        val blocks = rows.flatMap { codeIn(it.message.content) }
        if (blocks.isEmpty()) return say("No code blocks in this conversation.")
        searchList("Code blocks", blocks.mapIndexed { i, c -> "Block ${i + 1}: " + c.lineSequence().first().take(80) },
            actions = { index -> listOf<Pair<String, () -> Unit>>(
                "Copy" to { copy(blocks[index], "Code block") },
                "Read" to { readText("Code block ${index + 1}", blocks[index]) },
            ) }) { copy(blocks[it], "Code block") }
    }

    private fun browseLinks() {
        if (conversationId.isEmpty()) return say("Open a conversation first.")
        val links = rows.flatMap { linksWithText(it.message.content) }.distinctBy { it.second }
        if (links.isEmpty()) return say("No links in this conversation.")
        fun open(index: Int) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(links[index].second)))
        searchList("Links", links.map { (text, url) -> if (text == url) url else "$text, $url" },
            actions = { index -> listOf<Pair<String, () -> Unit>>(
                "Open" to { open(index) },
                "Copy" to { copy(links[index].second, "Link") },
                "Copy as Markdown" to { copy("[${links[index].first}](${links[index].second})", "Link as Markdown") },
            ) }) { open(it) }
    }

    /** Answers [user] again. Later messages are removed only after confirmation. */
    private fun answer(user: MessageRow) {
        if (controller.running(conversationId)) return say("This chat is already working. Choose Stop first.")
        val later = rows.count { it.id > user.id }
        val run = {
            store.deleteMessagesAfter(conversationId, user.id)
            store.updateMessage(user.id, user.message.content, "complete")
            // The agent's session still holds the removed answer: start a new one from this history.
            controller.setAgentSession(conversationId, null, "")
            reloadAccounts()
            val account = currentAccount()
            if (account == null) say("Add an account first: open Menu, then Accounts.")
            else {
                val history = store.rows(conversationId).filter { it.state == "complete" || it.id == user.id }.map { it.message }
                try { controller.send(conversationId, ChatRequest(account, currentProfile(), history), deviceActions = false, saveUser = false) }
                catch (e: Exception) { say(ChatController.safeError(e)) }
                refresh()
            }
        }
        if (later == 0) run() else confirm("This removes the $later later ${if (later == 1) "message" else "messages"} in this conversation and sends again. Continue?") { run() }
    }

    private fun regenerate(response: MessageRow) {
        val user = rows.lastOrNull { it.id < response.id && it.message.role == "user" } ?: return say("There is no message of yours before this response.")
        answer(user)
    }

    private fun editMessage(row: MessageRow, resend: Boolean) {
        if (controller.running(conversationId)) return say("This chat is already working. Choose Stop first.")
        val field = input(row.message.content, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        form(if (resend) "Edit and resend" else "Edit message", listOf(labeled("Message text", field))) {
            val text = field.text.toString().trim()
            if (text.isEmpty() && row.message.attachments.isEmpty()) return@form "The message cannot be empty."
            store.updateMessage(row.id, text, "complete")
            refresh()
            if (resend) answer(rows.first { it.id == row.id }) else say("Message edited")
            null
        }
    }

    // Lists and dialogs

    internal fun pick(title: String, items: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _, which -> onPick(which) }.setNegativeButton("Cancel", null).show()
    }

    /** A filterable list for long collections such as models and conversations. */
    internal fun searchList(title: String, items: List<String>, extra: Pair<String, () -> Unit>? = null, neutral: Pair<String, () -> Unit>? = null,
                           actions: ((Int) -> List<Pair<String, () -> Unit>>)? = null, filterChoice: Pair<String, () -> Unit>? = null, onPick: (Int) -> Unit) {
        val shown = items.indices.toMutableList()
        var dialog: AlertDialog? = null
        // Item actions close the list first; most open their own dialog or change the list.
        val itemActions = { position: Int -> actions?.invoke(shown[position]).orEmpty().map { (label, run) -> label to { dialog?.dismiss(); run() } } }
        val listAdapter = actionAdapter(items.toMutableList(), itemActions)
        val filter = input("")
        val list = ListView(this).apply { adapter = listAdapter; contentDescription = title }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        filterChoice?.let { (label, choose) -> box.addView(button(label) { dialog?.dismiss(); choose() }) }
        box.addView(labeled("Filter", filter))
        box.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
        val builder = AlertDialog.Builder(this).setTitle("$title (${items.size})").setView(box).setNegativeButton("Close", null)
        extra?.let { (label, action) -> builder.setPositiveButton(label) { _, _ -> action() } }
        neutral?.let { (label, action) -> builder.setNeutralButton(label) { _, _ -> action() } }
        dialog = builder.show()
        list.setOnItemClickListener { _, _, position, _ -> dialog?.dismiss(); onPick(shown[position]) }
        if (actions != null) list.setOnItemLongClickListener { _, _, position, _ -> actionMenu(itemActions(position)); true }
        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s.toString().trim()
                shown.clear(); shown.addAll(items.indices.filter { items[it].contains(query, true) })
                listAdapter.clear(); listAdapter.addAll(shown.map { items[it] })
            }
        })
    }

    /** Keeps the form open and reports the problem when [save] returns an error. */
    internal fun form(title: String, fields: List<View>, save: () -> String?) {
        val error = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)); addView(error); fields.forEach(::addView) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val problem = try { save() } catch (e: Exception) { ChatController.safeError(e) }
            if (problem == null) { dialog.dismiss(); reloadAccounts(); refresh() } else error.text = problem
        }
    }

    internal fun textPrompt(title: String, value: String, save: (String) -> Unit) {
        val field = input(value)
        form(title, listOf(labeled(title, field))) { val text = field.text.toString().trim(); if (text.isEmpty()) "Enter a value." else { save(text); null } }
    }

    internal fun confirm(message: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle("Confirm").setMessage(message).setPositiveButton("Yes") { _, _ -> action() }.setNegativeButton("No", null).show()
    }

    // Conversations

    private fun showConversations() {
        val all = store.conversations()
        if (all.isEmpty()) return say("No saved conversations yet.")
        val memberships = store.groupsByConversation()
        val groups = memberships.values.flatten().distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        val groupFilter = prefs.getString("conversation_group_filter", null)?.takeIf { it.isEmpty() || it in groups }
        val visible = when (groupFilter) {
            null -> all
            "" -> all.filter { it.id !in memberships }
            else -> all.filter { groupFilter in memberships[it.id].orEmpty() }
        }
        val groupLabel = when (groupFilter) {
            null -> "All conversations"
            "" -> "Ungrouped conversations"
            else -> "Group: $groupFilter"
        }
        fun actions(chosen: Conversation) = listOf<Pair<String, () -> Unit>>(
            "Open" to { openConversation(chosen.id) },
            (if (chosen.pinned) "Unpin" else "Pin") to { store.setPinned(chosen.id, !chosen.pinned); showConversations() },
            "Archive" to { archiveConversation(chosen) },
            "Rename" to { textPrompt("Conversation title", chosen.title) { store.rename(chosen.id, it) } },
            "Groups" to { editConversationGroups(chosen) },
            "Export" to { export(chosen.id) },
            "Copy" to { copyConversation(chosen.id) },
            "Delete" to { confirm("Delete ${chosen.title}? This cannot be undone.") { store.deleteConversation(chosen.id); refresh(); say("Conversation deleted") } },
        )
        val labels = visible.map { chat ->
            val memberOf = memberships[chat.id].orEmpty()
            chat.title + (if (controller.running(chat.id)) ", working" else "") +
                (if (memberOf.isEmpty()) "" else ", groups: ${memberOf.joinToString()}") +
                (if (chat.pinned) ", pinned" else "")
        }
        searchList("Conversations", labels, "New chat" to ::newChat,
            "Search messages" to { textPrompt("Search messages", "") { query -> searchMessages(query) } },
            actions = { actions(visible[it]) },
            filterChoice = "Show: $groupLabel" to {
                val choices = listOf(null, "") + groups
                pick("Show conversations", listOf("All conversations", "Ungrouped conversations") + groups.map { "Group: $it" }) {
                    prefs.edit().putString("conversation_group_filter", choices[it]).apply()
                    showConversations()
                }
            }) { openConversation(visible[it].id) }
    }

    /** Archives [chosen] and says so, with how many conversations are left in the main list. */
    private fun archiveConversation(chosen: Conversation) {
        store.setArchived(chosen.id, true)
        if (chosen.id == conversationId) newChat()
        refresh()
        say("Archived ${chosen.title}, ${store.conversations().size} conversations left")
    }

    private fun showArchivedConversations() {
        val archived = store.archivedConversations()
        if (archived.isEmpty()) return say("No archived conversations.")
        fun restore(chosen: Conversation) {
            store.setArchived(chosen.id, false)
            refresh()
            say("Restored ${chosen.title}, ${store.archivedConversations().size} archived conversations left")
        }
        val labels = archived.map { chat -> chat.title + ", archived" + (if (chat.pinned) ", pinned" else "") }
        searchList("Archived conversations", labels,
            actions = { i -> listOf<Pair<String, () -> Unit>>(
                "Restore" to { restore(archived[i]) },
                "Delete" to { confirm("Delete ${archived[i].title}? This cannot be undone.") { store.deleteConversation(archived[i].id); refresh(); say("Conversation deleted") } },
            ) }) { restore(archived[it]) }
    }

    private fun editConversationGroups(chat: Conversation) {
        val memberships = store.groupsByConversation()
        val current = memberships[chat.id].orEmpty()
        val groups = memberships.values.flatten().distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        val actions = listOf<Pair<String, () -> Unit>>("New group" to {
            textPrompt("Group name", "") { name ->
                store.addConversationGroup(chat.id, name)
                showConversations()
            }
        }) + groups.map { name ->
            if (name in current) "Remove from $name" to {
                store.removeConversationGroup(chat.id, name)
                showConversations()
            } else "Add to $name" to {
                store.addConversationGroup(chat.id, name)
                showConversations()
            }
        }
        pick("Groups for ${chat.title}", actions.map { it.first }) { actions[it].second() }
    }

    /** Finds conversations whose message text matches [query], not just their titles. */
    private fun searchMessages(query: String) {
        val matches = store.conversations(query)
        if (matches.isEmpty()) return say("No conversations have messages matching $query.")
        searchList("Conversations matching $query", matches.map { it.title }) { openConversation(matches[it].id) }
    }

    internal fun openConversation(id: String) {
        if (conversationId.isNotEmpty()) store.setDraft(conversationId, composer.text.toString())
        conversationId = id
        keepOpen(id)
        composer.setText(conversation()?.draft.orEmpty())
        refresh()
        val open = openChats
        val working = if (controller.running(id)) ", working" else ""
        say("Opened ${heading.text}$working" + if (open.size > 1) ", chat ${open.indexOf(id) + 1} of ${open.size}" else "")
    }

    // Open chats: desktop's Chat tabs. Each chat can run its own task while you read or write in another.

    private fun cycleChat(step: Int) {
        val open = openChats
        if (open.isEmpty() || open == listOf(conversationId)) return say("No other open chats. Open one from Conversations.")
        val index = open.indexOf(conversationId)
        openConversation(if (index < 0) (if (step > 0) open.first() else open.last()) else open[(index + step).mod(open.size)])
    }

    private fun closeChat() {
        if (conversationId.isEmpty()) return say("This chat is not saved yet, so there is nothing to close.")
        val open = openChats
        val index = open.indexOf(conversationId).coerceAtLeast(0)
        val note = if (controller.running(conversationId)) " It keeps working; reopen it from Conversations." else ""
        store.setDraft(conversationId, composer.text.toString())
        val rest = open - conversationId
        openChats = rest
        if (rest.isEmpty()) {
            conversationId = ""
            composer.setText("")
            refresh()
            say("Chat closed.$note New conversation")
        } else {
            openConversation(rest[index.coerceAtMost(rest.size - 1)])
            say("Chat closed.$note Now in ${heading.text}")
        }
    }

    private fun showOpenChats() {
        val open = openChats
        if (open.isEmpty()) return say("No open chats. Open one from Conversations.")
        val titles = store.conversations().associate { it.id to it.title }
        fun label(id: String) = (titles[id] ?: "Chat") + (if (id == conversationId) ", current" else "") + (if (controller.running(id)) ", working" else "")
        searchList("Open chats", open.map(::label), "New chat" to ::newChat,
            actions = { i -> listOf<Pair<String, () -> Unit>>(
                "Switch to" to { openConversation(open[i]) },
                "Close" to { if (open[i] == conversationId) closeChat() else { openChats = openChats - open[i]; say("Chat closed") } },
            ) }) { openConversation(open[it]) }
    }

    private var exportId = ""
    private var exportFormat = "md"
    @Suppress("DEPRECATION")
    private fun export(id: String) {
        val formats = listOf("Markdown" to ("md" to "text/markdown"), "Web page (HTML)" to ("html" to "text/html"), "Plain text" to ("txt" to "text/plain"))
        pick("Export format", formats.map { it.first }) { index ->
            exportId = id
            exportFormat = formats[index].second.first
            val title = store.conversation(id)?.title ?: "conversation"
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(formats[index].second.second)
                .putExtra(Intent.EXTRA_TITLE, title.replace(Regex("[\\\\/:*?\"<>|]"), " ").take(60) + "." + exportFormat), REQUEST_EXPORT)
        }
    }

    private fun copyConversation(id: String) {
        val conversation = store.conversation(id) ?: return say("Open a conversation first.")
        copy(Export.plainText(conversation.title, store.messages(id)), "Conversation")
    }

    // Menu

    private fun showMenu() {
        val entries = mutableListOf<Pair<String, () -> Unit>>(
            "Open chats" to ::showOpenChats, "Next chat" to { cycleChat(1) }, "Previous chat" to { cycleChat(-1) }, "Close chat" to ::closeChat,
            "Archived conversations" to ::showArchivedConversations,
            "Accounts" to ::showAccounts, "Profiles" to ::showProfiles, "On-device models" to ::showLocalModels,
            "Scheduled prompts" to { startActivity(Intent(this, ScheduleActivity::class.java)) },
            "Remote conversations" to { startActivity(Intent(this, org.blindpilot.android.remote.RemoteActivity::class.java)) },
            "Coding agent" to agentMenu::show,
            "Hermes sessions" to ::showHermesSessions, "Hermes commands" to ::showHermesCommands,
            "Rename conversation" to { conversation()?.let { c -> textPrompt("Conversation title", c.title) { store.rename(c.id, it) } } ?: say("Open a conversation first.") },
            "Export conversation" to { if (conversationId.isEmpty()) say("Open a conversation first.") else export(conversationId) },
            "Copy conversation" to { if (conversationId.isEmpty()) say("Open a conversation first.") else copyConversation(conversationId) },
            "Browse code blocks" to ::browseCode,
            "Browse links" to ::browseLinks,
            "Conversation settings" to ::chatSettings, "Browse messages by type" to ::browseMessages, "Response speech for this conversation" to ::responseSpeech,
            "Jump to latest response" to ::jumpToLatest,
            "Repeat last announcement" to ::repeatAnnouncement,
            "Delete conversation" to { conversation()?.let { c -> confirm("Delete ${c.title}? This cannot be undone.") { store.deleteConversation(c.id); newChat() } } ?: say("Open a conversation first.") },
            "Compact conversation" to { compact() }, "Task status" to { readText("Task status", controller.taskReport()) }, "Voice conversation" to ::startVoice, "Usage report" to ::showUsage,
            "Device assistance" to ::showDeviceAssistance, "Preferences" to ::showPreferences, "Speech output and events" to ::speechSettings, "Sound packs" to ::soundPacks, "Stop speech" to { feedback.stop() }, "Diagnostics" to ::showDiagnostics, "Storage" to ::showStorage, "Use as digital assistant" to ::showAssistant,
            "Check for updates" to { checkForUpdates(quiet = false) }, "Help" to ::showHelp,
            "Report an issue on GitHub" to ::showReportIssue, "About" to ::showAbout,
        )
        // Shown only when a turn in the current conversation reported usage, matching the rule
        // that unreported usage stays invisible rather than showing as zero.
        if (conversationId.isNotEmpty() && controller.conversationUsage(conversationId) != null) {
            val at = entries.indexOfFirst { it.first == "Usage report" }
            entries.add(if (at >= 0) at + 1 else entries.size, "Conversation usage" to ::showConversationUsage)
        }
        pick("Menu", entries.map { it.first }) { entries[it].second() }
    }

    private fun showPrompts() {
        val prompts = store.prompts()
        val items = prompts.map { it.first } + "Save current message as a prompt"
        pick("Saved prompts", items) { index ->
            if (index == prompts.size) {
                val body = composer.text.toString().trim()
                if (body.isEmpty()) say("Write the prompt in the message field first.") else textPrompt("Prompt title", "") { store.savePrompt(it, body); say("Prompt saved") }
            } else pick(prompts[index].first, listOf("Insert", "Edit", "Move up", "Move down", "Delete")) { action ->
                when (action) {
                    0 -> { composer.text.insert(composer.selectionStart.coerceAtLeast(0), prompts[index].second); composer.requestFocus() }
                    1 -> editPrompt(prompts[index])
                    2, 3 -> {
                        val up = action == 2
                        if (store.movePrompt(prompts[index].first, if (up) -1 else 1)) say("Moved to ${(if (up) index else index + 2)} of ${prompts.size}")
                        else say(if (up) "Already first" else "Already last")
                    }
                    else -> { store.deletePrompt(prompts[index].first); say("Prompt deleted") }
                }
            }
        }
    }

    private fun editPrompt(prompt: Pair<String, String>) {
        val title = input(prompt.first)
        val body = input(prompt.second, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        form("Edit prompt", listOf(labeled("Prompt title", title), labeled("Prompt text", body))) {
            val newTitle = title.text.toString().trim()
            val newBody = body.text.toString().trim()
            if (newTitle.isEmpty()) return@form "Enter a title."
            if (newBody.isEmpty()) return@form "Enter the prompt text."
            store.updatePrompt(prompt.first, newTitle, newBody)
            say("Prompt updated")
            null
        }
    }

    // Accounts

    private fun chooseAccount() {
        reloadAccounts()
        if (accounts.isEmpty()) return showAccounts()
        pick("Use account", accounts.map { "${it.name}, ${providerLabel(it.provider)}" }) { index -> useAccount(accounts[index]) }
    }

    internal fun useAccount(account: Account) {
        prefs.edit().putString("account", account.id).apply()
        // Coming back later must not resume a session that missed the messages in between.
        if (conversation()?.accountId != account.id) controller.setAgentSession(conversationId, null, "")
        conversation()?.let { store.setConversationAccount(it.id, account.id, it.profileId) }
        refresh()
        say("Using ${account.name}")
    }

    private fun showAccounts() {
        reloadAccounts()
        val items = accounts.map { "${it.name}, ${providerLabel(it.provider)}" } + "Add account"
        pick("Accounts", items) { index ->
            if (index == accounts.size) return@pick addAccount()
            val account = accounts[index]
            val actions = mutableListOf("Use now", "Edit", "Delete")
            if (account.provider == "chatgpt") actions.add(1, "Sign in with ChatGPT")
            pick(account.name, actions) { action ->
                when (actions[action]) {
                    "Use now" -> useAccount(account)
                    "Edit" -> editAccount(account)
                    "Sign in with ChatGPT" -> signInChatGpt(account)
                    "Delete" -> confirm("Delete account ${account.name}? Its saved credentials are removed.") { store.deleteAccount(account.id); reloadAccounts(); refresh() }
                }
            }
        }
    }

    private fun addAccount() {
        val ids = ProviderCatalog.providers.map { it.id } + listOf(Account.REMOTE_AGENT, Account.LOCAL_AGENT, Account.CLAUDE_AGENT, Account.CODEX_AGENT, "hermes", "local", "samsung")
        pick("Account type", ids.map(::providerLabel)) { index ->
            when (val id = ids[index]) {
                "samsung" -> AlertDialog.Builder(this).setTitle("Samsung Galaxy AI").setMessage(SAMSUNG_PENDING).setPositiveButton("OK", null).show()
                "hermes" -> editAccount(Account(name = "Hermes", provider = "hermes"))
                "local" -> editAccount(Account(name = "On-device", provider = "local"))
                Account.REMOTE_AGENT -> editAccount(Account(name = "OpenCode", provider = id))
                Account.LOCAL_AGENT -> editAccount(Account(name = "On-device agent", provider = id))
                Account.CLAUDE_AGENT -> editAccount(Account(name = "Claude Code", provider = id))
                Account.CODEX_AGENT -> editAccount(Account(name = "Codex", provider = id))
                else -> editAccount(ProviderCatalog.defaults(id))
            }
        }
    }

    private fun editAccount(account: Account) {
        val isNew = accounts.none { it.id == account.id }
        val name = input(account.name)
        fun saved(updated: Account) {
            store.saveAccount(updated)
            if (isNew) { prefs.edit().putString("account", updated.id).apply(); conversation()?.let { store.setConversationAccount(it.id, updated.id, it.profileId) } }
        }
        if (account.isAgent) return agentMenu.edit(account, labeled("Account name", name), { name.text.toString() }, isNew, ::saved)
        val baseUrl = input(account.baseUrl, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val secret = input(account.apiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val model = input(account.model)
        val apiMode = spinner(listOf("auto", "chat_completions", "responses", "messages"), account.apiMode)
        val auth = spinner(listOf("token", "password"), account.credential.takeIf { it in setOf("token", "password") } ?: "token")
        val username = input(account.username)
        val headers = input(account.customHeaders)
        val body = input(account.customBody)
        val fields = mutableListOf<View>(labeled("Account name", name))
        when (account.provider) {
            "hermes" -> fields += listOf(labeled("Gateway address, for example wss://host/api/ws", baseUrl), labeled("Authentication", auth),
                labeled("Username, for password authentication", username), labeled("Session token or password", secret), labeled("Model, optional", model))
            "local" -> fields += TextView(this).apply { text = "Choose the model file with the Model button after saving. Install models from Menu, On-device models." }
            "chatgpt" -> fields += TextView(this).apply { text = "After saving, choose Sign in with ChatGPT. An OpenAI API key cannot use a ChatGPT plan." }
            else -> {
                if (account.provider == "openai_compatible") fields += listOf(labeled("Base URL", baseUrl), labeled("API mode", apiMode))
                if (account.provider == "ollama") fields += labeled("Base URL", baseUrl)
                fields += listOf(labeled(if (account.provider == "ollama") "API key, optional" else "API key", secret), labeled("Model ID, or choose later with the Model button", model),
                    labeled("Custom headers, JSON object", headers), labeled("Custom request fields, JSON object", body))
            }
        }
        form(if (isNew) "Add ${providerLabel(account.provider)} account" else "Edit ${account.name}", fields) {
            if (name.text.isBlank()) return@form "Enter an account name."
            val updated = when (account.provider) {
                "hermes" -> account.copy(baseUrl = HermesBackend.normalizedEndpoint(baseUrl.text.toString()), credential = auth.selectedItem as String,
                    username = username.text.toString().trim(), apiKey = secret.text.toString(), model = model.text.toString().trim())
                "local", "chatgpt" -> account
                else -> account.copy(baseUrl = baseUrl.text.toString().trim(), apiMode = if (account.provider == "openai_compatible") apiMode.selectedItem as String else account.apiMode,
                    apiKey = secret.text.toString().trim(), model = model.text.toString().trim(), customHeaders = headers.text.toString().ifBlank { "{}" }, customBody = body.text.toString().ifBlank { "{}" })
            }.copy(name = name.text.toString().trim())
            if (updated.provider == "hermes" && updated.credential == "password" && updated.username.isBlank()) return@form "Enter the Hermes username."
            saved(updated)
            if (isNew && updated.provider == "chatgpt") signInChatGpt(updated)
            null
        }
    }

    private fun signInChatGpt(account: Account) = task("Waiting for ChatGPT sign-in in your browser. Choose Stop to cancel.") { cancel ->
        val result = controller.auth.signIn(cancel, { url -> ui { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } },
            account.takeIf { it.credential.trimStart().startsWith("{") })
        store.saveAccount(account.copy(credential = result.credential, name = if (account.name == "ChatGPT plan") result.label else account.name))
        "Signed in to ChatGPT as ${result.label}"
    }

    private fun chooseModel() {
        val account = currentAccount() ?: return say("Add an account first: open Menu, then Accounts.")
        val chat = conversationId
        fun save(model: String) {
            recordRecentModel(model)
            if (chat.isEmpty()) store.saveAccount(account.copy(model = model))
            else if (chat == conversationId) store.setChatProfile(chat, currentProfile().copy(model = model, accountId = account.id))
            else return say("Conversation changed. Model unchanged.")
            reloadAccounts()
            refresh()
            say("Model set to ${modelName(account.copy(model = model))}")
        }
        when (account.provider) {
            "samsung" -> say(SAMSUNG_PENDING)
            "local" -> {
                val installed = models.list()
                if (installed.isEmpty()) return say("No on-device models installed. Open Menu, then On-device models.")
                pick("On-device model", installed.map { "${it.name}, ${size(it.bytes)}" }) { save(installed[it].path) }
            }
            else -> task("Loading models for ${account.name}") { cancel ->
                val backend = controller.backend(account, cancel)
                val ids = backend.models(account, cancel)
                val dates = ids.associateWith { (backend as? CloudBackend)?.created(account, it) ?: 0L }
                ui { showModels(ids, dates, account.model, save = ::save) }
                "${ids.size} models available"
            }
        }
    }

    private fun favouriteModels() = ModelPickerGroups.decode(prefs.getString(FAVOURITE_MODELS_KEY, "").orEmpty())

    private fun recentModels() = ModelPickerGroups.decode(prefs.getString(RECENT_MODELS_KEY, "").orEmpty())

    /** Records [model] as most recently used, so the picker can offer it again near the top. */
    private fun recordRecentModel(model: String) {
        if (model.isBlank()) return
        prefs.edit().putString(RECENT_MODELS_KEY, ModelPickerGroups.encode(ModelPickerGroups.recordRecent(recentModels(), model))).apply()
    }

    private fun toggleFavouriteModel(model: String) {
        val favourites = ModelPickerGroups.toggleFavourite(favouriteModels(), model)
        prefs.edit().putString(FAVOURITE_MODELS_KEY, ModelPickerGroups.encode(favourites)).apply()
        say(if (model in favourites) "$model added to favourites" else "$model removed from favourites")
    }

    private fun showModels(all: List<String>, dates: Map<String, Long>, current: String, showHidden: Boolean = false, save: (String) -> Unit) {
        val hidden = ModelPickerGroups.decode(prefs.getString(HIDDEN_MODELS_KEY, "").orEmpty())
        val ids = if (showHidden) all.filter { it in hidden } else all - hidden.toSet()
        val hiddenCount = all.count { it in hidden }
        fun again(hiddenToo: Boolean = showHidden) = showModels(all, dates, current, hiddenToo, save)
        val order = prefs.getString("model_sort", MODEL_SORTS.first()).orEmpty()
        val sorted = when (order) {
            "Newest first" -> ids.sortedByDescending { dates[it] ?: 0 }
            "Oldest first" -> ids.sortedBy { dates[it]?.takeIf { d -> d > 0 } ?: Long.MAX_VALUE }
            "Z to A" -> ids.sortedWith(String.CASE_INSENSITIVE_ORDER).reversed()
            else -> ids.sortedWith(String.CASE_INSENSITIVE_ORDER)
        }
        val undated = order.endsWith("first") && dates.values.none { it > 0 }
        // Favourites pin to the top, then recent models, then the rest in the chosen sort order.
        // Each row says its group in the label, in the same style as pinned conversations.
        val entries = ModelPickerGroups.arrange(sorted, favouriteModels(), recentModels())
        val labels = entries.map { entry ->
            entry.model + when (entry.group) {
                ModelPickerGroups.GROUP_FAVOURITE -> ", favourite"
                ModelPickerGroups.GROUP_RECENT -> ", recent"
                else -> ""
            }
        }
        searchList("${if (showHidden) "Hidden models" else "Models"}, $order${if (undated) "; this provider gives no dates" else ""}", labels,
            "Enter model ID" to { textPrompt("Model ID", current) { save(it) } },
            "Sort" to { pick("Sort models", MODEL_SORTS) { prefs.edit().putString("model_sort", MODEL_SORTS[it]).apply(); again() } },
            actions = { index ->
                val entry = entries[index]
                listOf((if (entry.group == ModelPickerGroups.GROUP_FAVOURITE) "Remove from favourites" else "Add to favourites") to {
                    toggleFavouriteModel(entry.model); again()
                }, (if (showHidden) "Show in the model list" else "Hide from the model list") to {
                    prefs.edit().putString(HIDDEN_MODELS_KEY, ModelPickerGroups.encode(ModelPickerGroups.toggleFavourite(hidden, entry.model))).apply()
                    say(if (showHidden) "${entry.model} is shown again" else "${entry.model} is hidden"); again()
                })
            }, filterChoice = if (showHidden) "Show all other models" to { again(false) } else if (hiddenCount > 0) "Show hidden models ($hiddenCount)" to { again(true) } else null) { save(entries[it].model) }
    }

    // Profiles

    private fun chooseProfile() {
        val all = store.profiles()
        pick("Use profile", all.map { it.name }) { index -> useProfile(all[index]) }
    }

    private fun useProfile(profile: Profile) {
        reloadAccounts()
        val account = accounts.find { it.id == profile.accountId }?.let { if (profile.model.isBlank()) it else it.copy(model = profile.model).also(store::saveAccount) }
        prefs.edit().putString("profile", profile.id).apply { if (account != null) putString("account", account.id) }.apply()
        conversation()?.let { store.setChatProfile(it.id, null); store.setConversationAccount(it.id, account?.id ?: it.accountId, profile.id) }
        reloadAccounts()
        refresh()
        say("Using profile ${profile.name}" + (account?.let { ", ${it.name}, ${modelName(it)}" } ?: ""))
    }

    private fun showProfiles() {
        val all = store.profiles()
        pick("Profiles", all.map { it.name } + "Add profile") { index ->
            if (index == all.size) return@pick editProfile(Profile(name = "New profile"))
            pick(all[index].name, listOf("Edit", "Delete")) { action ->
                if (action == 0) editProfile(all[index])
                else if (all.size == 1) say("Keep at least one profile.")
                else confirm("Delete profile ${all[index].name}?") { store.deleteProfile(all[index].id); refresh() }
            }
        }
    }

    private fun chatSettings() {
        val chat = conversation() ?: return say("Open a conversation first.")
        val account = currentAccount()
        pick("Conversation settings", listOf("Model and instructions", "Response speech", "Event sounds", "Restore defaults")) { choice ->
            when (choice) {
                0 -> editProfile(currentProfile().copy(accountId = account?.id.orEmpty(), model = account?.model.orEmpty()), chat.id)
                1 -> responseSpeech()
                2 -> pick("Event sounds", listOf("Use Preferences", "On", "Off")) { mode ->
                    prefs.edit().apply { if (mode == 0) remove("sounds_${chat.id}") else putBoolean("sounds_${chat.id}", mode == 1) }.apply()
                    say("Sound settings updated.")
                }
                3 -> {
                    store.setChatProfile(chat.id, null)
                    prefs.edit().remove("sounds_${chat.id}").remove("read_reply_${chat.id}").remove("live_${chat.id}").apply()
                    refresh()
                    say("Using the profile and general preferences.")
                }
            }
        }
    }

    private fun editProfile(profile: Profile, chatId: String? = null) {
        val name = input(profile.name)
        val system = input(profile.systemPrompt, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { minLines = 3 }
        val number = InputType.TYPE_CLASS_NUMBER
        val temperature = input(profile.temperature.toString(), number or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val maxTokens = input(profile.maxTokens.toString(), number)
        val context = input(profile.contextSize.toString(), number)
        val efforts = listOf("", "none", "minimal", "low", "medium", "high", "xhigh", "max")
        val effort = spinner(efforts.map { it.ifEmpty { "Provider default" } }, profile.reasoningEffort.ifEmpty { "Provider default" })
        val streaming = CheckBox(this).apply { text = "Stream responses"; isChecked = profile.streaming }
        val tools = profile.serverTools.toMutableSet()
        val toolIds = ProviderCatalog.serverTools.keys.toList()
        val toolsButton = Button(this).apply { isAllCaps = false }
        fun toolsLabel() { toolsButton.text = "OpenRouter server tools: ${if (tools.isEmpty()) "none" else tools.joinToString { ProviderCatalog.serverTools[it].orEmpty() }}" }
        toolsLabel()
        toolsButton.setOnClickListener {
            val checked = toolIds.map { it in tools }.toBooleanArray()
            AlertDialog.Builder(this).setTitle("Server tools run at OpenRouter, not on this device")
                .setMultiChoiceItems(ProviderCatalog.serverTools.values.toTypedArray(), checked) { _, which, on -> if (on) tools.add(toolIds[which]) else tools.remove(toolIds[which]) }
                .setPositiveButton("Done") { _, _ -> toolsLabel() }.show()
        }
        reloadAccounts()
        val account = spinner(listOf("Keep current account") + accounts.map { it.name }, accounts.find { it.id == profile.accountId }?.name ?: "")
        val model = input(profile.model)
        val fields = if (chatId == null) listOf(labeled("Profile name", name), labeled("Default account", account),
            labeled("Default model ID, used with the default account", model)) else listOf(labeled("Model ID for this chat", model))
        form(if (chatId == null) "Profile" else "Conversation settings", fields + listOf(
            labeled("System prompt", system), labeled("Temperature, 0 to 2", temperature),
            labeled("Maximum output tokens", maxTokens), labeled("Context size for on-device models", context), labeled("Reasoning effort", effort), streaming, toolsButton)) {
            val t = temperature.text.toString().toDoubleOrNull()?.takeIf { it in 0.0..2.0 } ?: return@form "Temperature must be a number from 0 to 2."
            val m = maxTokens.text.toString().toIntOrNull()?.takeIf { it > 0 } ?: return@form "Maximum output tokens must be a positive number."
            val c = context.text.toString().toIntOrNull()?.takeIf { it in 128..16384 } ?: return@form "Context size must be from 128 to 16384."
            if (name.text.isBlank()) return@form "Enter a profile name."
            val updated = profile.copy(name = name.text.toString().trim(), systemPrompt = system.text.toString(), temperature = t, maxTokens = m, contextSize = c,
                reasoningEffort = efforts[effort.selectedItemPosition], streaming = streaming.isChecked, serverTools = toolIds.filter { it in tools },
                accountId = if (chatId != null) profile.accountId else accounts.getOrNull(account.selectedItemPosition - 1)?.id.orEmpty(), model = model.text.toString().trim())
            if (chatId == null) store.saveProfile(updated) else store.setChatProfile(chatId, updated)
            null
        }
    }

    // On-device models

    private fun showLocalModels() {
        val installed = models.list()
        val items = installed.map { "${it.name}, ${size(it.bytes)}" } + listOf("Browse Hugging Face models", "Import GGUF file", "Download model from address")
        pick("On-device models", items) { index ->
            when (index) {
                installed.size -> browseModels()
                installed.size + 1 -> importModel()
                installed.size + 2 -> downloadModel()
                else -> {
                    val model = installed[index]
                    pick(model.name, listOf("Use in on-device account", "Delete")) { action ->
                        if (action == 0) {
                            reloadAccounts()
                            val account = (accounts.find { it.provider == "local" } ?: Account(name = "On-device", provider = "local")).copy(model = model.path)
                            store.saveAccount(account); useAccount(account)
                        } else confirm("Delete ${model.name}? It is removed from this tablet.") {
                            controller.unloadLocal(); models.delete(model.path); say("${model.name} deleted")
                        }
                    }
                }
            }
        }
    }

    private fun browseModels() {
        val query = input("")
        val sorts = ModelCatalog.SORTS.keys.toList()
        val sort = spinner(sorts, sorts.first())
        form("Browse Hugging Face models", listOf(labeled("Search, for example qwen3 or gemma; blank lists all", query), labeled("Sort by", sort))) {
            val text = query.text.toString()
            val order = ModelCatalog.SORTS.getValue(sort.selectedItem as String)
            task("Searching Hugging Face") { cancel ->
                val results = catalog.search(text, order, cancel)
                ui {
                    searchList("GGUF models", results.map { "${it.id}, ${it.downloads} downloads, ${it.likes} likes${if (it.gated) ", access request required" else ""}" }) { index ->
                        if (results[index].gated) say("${results[index].id} requires an access request on Hugging Face. Choose another model.") else browseFiles(results[index].id)
                    }
                }
                "${results.size} models found"
            }
            null
        }
    }

    private fun browseFiles(modelId: String) = task("Listing files in $modelId") { cancel ->
        val files = catalog.files(modelId, cancel)
        val memory = android.app.ActivityManager.MemoryInfo().also { getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        ui {
            if (files.isEmpty()) say("$modelId has no single-file GGUF models this app can run.")
            else pick(modelId, files.map { "${it.name}, ${size(it.bytes)}${if (it.bytes > memory.totalMem / 2) ", likely too large for this device" else ""}" }) { index ->
                val file = files[index]
                confirm("Download ${file.name}, ${size(file.bytes)}? It is checked against the publisher's SHA-256 before use.") {
                    task("Downloading ${file.name}. Choose Stop to pause; downloading again resumes.") { c ->
                        "${models.download(file.url, file.name, file.sha256, c, progress("Downloading")).name} downloaded and verified"
                    }
                }
            }
        }
        "${files.size} files in $modelId"
    }

    @Suppress("DEPRECATION")
    private fun importModel() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQUEST_MODEL)

    private fun downloadModel() {
        val url = input("https://", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val name = input("")
        val hash = input("")
        form("Download model", listOf(labeled("GGUF download address", url), labeled("File name ending in .gguf", name),
            labeled("Publisher SHA-256 checksum, 64 characters", hash))) {
            val values = Triple(url.text.toString().trim(), name.text.toString().trim(), hash.text.toString().trim())
            task("Downloading ${values.second}. Choose Stop to pause; downloading again resumes.") { cancel ->
                val model = models.download(values.first, values.second, values.third, cancel, progress("Downloading"))
                "${model.name} downloaded and verified"
            }
            null
        }
    }

    internal fun progress(label: String): (Long, Long) -> Unit {
        var last = -1L
        return { done, total ->
            val step = if (total > 0) done * 10 / total else done / (100L * 1024 * 1024)
            if (step != last) { last = step; say(if (total > 0) "$label, ${step * 10} percent" else "$label, ${size(done)}") }
        }
    }

    private fun size(bytes: Long) = if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1L shl 30).toDouble()) else "${bytes / (1L shl 20)} MB"

    // Hermes

    private fun hermesAccount(): Account? = currentAccount()?.takeIf { it.provider == "hermes" } ?: run { say("Choose a Hermes account first."); null }

    private fun showHermesSessions() {
        val account = hermesAccount() ?: return
        task("Loading Hermes sessions") { cancel ->
            val sessions = HermesBackend().listSessions(account, cancel)
            ui {
                val labels = sessions.map { s -> "${s.title.ifBlank { s.preview.take(60).ifBlank { s.id } }}, ${s.messageCount} messages${if (s.active) ", running" else ""}" }
                searchList("Hermes sessions", labels, "New session" to {
                    store.saveAccount(account.copy(sessionId = "")); reloadAccounts(); newChat(); say("The next message starts a new Hermes session.")
                }) { index -> openHermesSession(account, sessions[index].id, labels[index]) }
            }
            "${sessions.size} Hermes sessions"
        }
    }

    private fun openHermesSession(account: Account, sessionId: String, title: String) {
        val chosen = account.copy(sessionId = sessionId)
        store.saveAccount(chosen)
        task("Loading Hermes history") { cancel ->
            val history = HermesBackend().history(chosen, cancel)
            ui {
                val id = store.newConversation(title.substringBefore(',').take(60), chosen.id, currentProfile().id)
                history.forEach { store.addMessage(id, it) }
                openConversation(id)
            }
            "Hermes session opened with ${history.size} messages"
        }
    }

    private fun showHermesCommands() {
        val account = hermesAccount() ?: return
        task("Loading Hermes commands") { cancel ->
            val commands = HermesBackend().slashCommands(account, cancel)
            ui { searchList("Hermes commands", commands) { index -> composer.setText(commands[index] + " "); composer.setSelection(composer.text.length); composer.requestFocus() } }
            "${commands.size} Hermes commands"
        }
    }

    // Device assistance and help

    private fun showDeviceAssistance() {
        val enabled = DeviceAccessibilityService.current != null
        AlertDialog.Builder(this).setTitle("Device assistance")
            .setMessage((if (enabled) "BlindPilot device assistance is on. " else "BlindPilot device assistance is off. ") +
                "When on, and when you check Let the model operate this device, the model reads the accessible screen and proposes one action at a time. " +
                "You approve every action. It works alongside TalkBack and Backtalk and never changes your screen reader settings. Stop ends a task; completed actions are not undone.")
            .setPositiveButton("Open Accessibility settings") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .setNegativeButton("Close", null).show()
    }

    private fun showHelp() {
        AlertDialog.Builder(this).setTitle("BlindPilot help").setMessage(HELP).setPositiveButton("Close", null).show()
    }

    /** Title and description typed here, then GitHub's new-issue page opens with both filled in. */
    private fun showReportIssue() {
        val summary = input("").apply { isSingleLine = true }
        val details = input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { minLines = 4 }
        val error = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(error); addView(labeled("Title", summary)); addView(labeled("Description", details))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Report an issue on GitHub").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Open GitHub", null).setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (summary.text.isBlank()) { error.text = "Enter a title."; return@setOnClickListener }
            val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "unknown"
            val device = "Android ${Build.VERSION.RELEASE} ${Build.MANUFACTURER} ${Build.MODEL}"
            val url = ReportIssue.url(summary.text.toString(), details.text.toString(), "BlindPilot $version on $device")
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            dialog.dismiss()
        }
    }

    private fun showAbout() {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "unknown"
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val description = TextView(this).apply { text = "BlindPilot for Android $version\n\nAn accessible AI chat client.\nMIT license.\n\nAuthor: serrebidev." }
        column.addView(description)
        for ((label, url) in listOf(
            "GitHub: serrebidev/BlindPilot-Android" to "https://github.com/serrebidev/BlindPilot-Android",
            "Forgejo: serrebi/BlindPilot-Android" to "https://git.serrebiradio.com/serrebi/BlindPilot-Android",
            "Projects: projects.serrebiradio.com" to "https://projects.serrebiradio.com",
            "Telegram: SerrebiProjects" to "https://t.me/SerrebiProjects",
            "Full credits (CREDITS.md)" to "https://git.serrebiradio.com/serrebi/BlindPilot-Android/src/branch/main/CREDITS.md",
        )) column.addView(button(label) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) })
        val scroll = ScrollView(this).apply { addView(column) }
        AlertDialog.Builder(this).setTitle("About BlindPilot").setView(scroll).setPositiveButton("Close", null).show()
    }

    // Preferences, updates, usage, compact and Ask Aside

    /** Every preference defaults on except sounds, enter-to-send and haptics, which default off. */
    private fun pref(key: String) = prefs.getBoolean(key, key !in setOf("read_replies", ChatController.PREF_SOUNDS, ChatController.PREF_ENTER_TO_SEND, ChatController.PREF_HAPTICS))

    /** Multiplier from the text size preference. An unset or unknown value is Default, so existing users see no change. */
    private fun textSizeMultiplier(): Float {
        val index = TEXT_SIZE_VALUES.indexOf(prefs.getString(ChatController.PREF_TEXT_SIZE, TEXT_SIZE_VALUES[0]))
        return TEXT_SIZE_MULTIPLIERS.getOrElse(index) { 1.0f }
    }

    /** A hardcoded text size, in sp, scaled by the text size preference. */
    private fun scaledTextSize(base: Float) = base * textSizeMultiplier()

    private fun showPreferences() {
        val options = listOf(
            "read_replies" to "Read a preview of completed responses in the open chat",
            ChatController.PREF_READ_BACK to "Read back each message when it is sent",
            ChatController.PREF_SOUNDS to "Play sounds when a message is sent, answered, or fails",
            ChatController.PREF_NOTIFY to "Notify when a task finishes while BlindPilot is in the background",
            ChatController.PREF_CHECK_UPDATES to "Check for updates at startup",
            ChatController.PREF_ENTER_TO_SEND to "Enter sends the message (hardware keyboard); when on, Enter will not insert a new line, use Shift+Enter for a new line",
            ChatController.PREF_HAPTICS to "Vibrate on send and completion",
        )
        val boxes = options.map { (key, label) -> CheckBox(this).apply { text = label; isChecked = pref(key) } }
        val workingValues = listOf("0", "2000", "5000")
        val workingSound = spinner(listOf("Off", "Every 2 seconds", "Every 5 seconds"),
            listOf("Off", "Every 2 seconds", "Every 5 seconds")[workingValues.indexOf(prefs.getString(ChatController.PREF_WORKING_SOUND, "0")).coerceAtLeast(0)])
        val archiveModes = listOf(AutoArchiveMode.OFF, AutoArchiveMode.DAYS, AutoArchiveMode.MAX)
        val archiveLabels = listOf("Off", "Archive after N days", "Keep at most N conversations")
        val currentArchiveMode = runCatching { AutoArchiveMode.valueOf(prefs.getString(ChatController.PREF_AUTO_ARCHIVE_MODE, AutoArchiveMode.OFF.name) ?: AutoArchiveMode.OFF.name) }.getOrDefault(AutoArchiveMode.OFF)
        val archiveMode = spinner(archiveLabels, archiveLabels[archiveModes.indexOf(currentArchiveMode)])
        val archiveValue = input(prefs.getInt(ChatController.PREF_AUTO_ARCHIVE_VALUE, 30).toString(), InputType.TYPE_CLASS_NUMBER)
        val themeBefore = AppTheme.preference(prefs)
        val theme = spinner(AppTheme.LABELS, AppTheme.LABELS[AppTheme.VALUES.indexOf(themeBefore)])
        val textSizeBefore = prefs.getString(ChatController.PREF_TEXT_SIZE, TEXT_SIZE_VALUES[0])
        val textSize = spinner(TEXT_SIZE_LABELS, TEXT_SIZE_LABELS[TEXT_SIZE_VALUES.indexOf(textSizeBefore).coerceAtLeast(0)])
        val busyValues = listOf("queue", "interrupt", "refuse")
        val busyLabels = listOf("Send the message after the current answer", "Stop the current answer and send", "Do not send")
        val whenBusy = spinner(busyLabels, busyLabels[busyValues.indexOf(prefs.getString(ChatController.PREF_WHEN_BUSY, "queue")).coerceAtLeast(0)])
        val autoCompact = input(prefs.getInt(ChatController.PREF_AUTO_COMPACT, 0).toString(), InputType.TYPE_CLASS_NUMBER)
        val shared = input(prefs.getString(ChatController.PREF_SHARED_INSTRUCTIONS, "").orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        form("Preferences", boxes + labeled("When you send while the chat is working", whenBusy) +
            labeled("Compact automatically before sending when a chat is longer than this many thousand tokens, 0 for never", autoCompact) +
            labeled("Instructions for every profile", shared) + labeled("Working sound", workingSound) + labeled("Auto-archive", archiveMode) +
            labeled("Auto-archive number: days for Archive after N days, conversations to keep for Keep at most N conversations", archiveValue) + labeled("Theme", theme) + labeled("Text size", textSize)) {
            val mode = archiveModes[archiveMode.selectedItemPosition]
            val number = archiveValue.text.toString().toIntOrNull()
            if (mode != AutoArchiveMode.OFF && (number == null || number < 1)) return@form "Enter an auto-archive number of at least 1, or choose Off for auto-archive."
            val compactAt = autoCompact.text.toString().ifBlank { "0" }.toIntOrNull()?.takeIf { it <= 10_000 } ?: return@form "The automatic compact number must be from 0 to 10000."
            val themeAfter = AppTheme.VALUES[theme.selectedItemPosition]
            val textSizeAfter = TEXT_SIZE_VALUES[textSize.selectedItemPosition]
            prefs.edit().apply {
                options.forEachIndexed { i, (key, _) -> putBoolean(key, boxes[i].isChecked) }
                putString(ChatController.PREF_WORKING_SOUND, workingValues[workingSound.selectedItemPosition])
                putString(ChatController.PREF_AUTO_ARCHIVE_MODE, mode.name)
                putInt(ChatController.PREF_AUTO_ARCHIVE_VALUE, number ?: 30)
                putString(ChatController.PREF_THEME, themeAfter)
                putString(ChatController.PREF_WHEN_BUSY, busyValues[whenBusy.selectedItemPosition])
                putInt(ChatController.PREF_AUTO_COMPACT, compactAt)
                putString(ChatController.PREF_SHARED_INSTRUCTIONS, shared.text.toString().trim())
                putString(ChatController.PREF_TEXT_SIZE, textSizeAfter)
            }.apply()
            say("Preferences saved")
            // Posted so the form dialog dismisses first; the new theme applies as the screen is rebuilt.
            if (themeAfter != themeBefore) theme.post { recreate() }
            if (textSizeAfter != textSizeBefore) textSize.post { recreate() }
            null
        }
    }

    internal fun compose(text: String) { composer.setText(text); composer.setSelection(text.length); composer.requestFocus() }

    private fun showStorage() = task("Measuring storage") { _ ->
        fun total(vararg files: File) = files.sumOf { f -> f.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() } }
        val folder = File(filesDir, "attachments")
        val waiting = attachmentsByChat.values.toList().flatMap { it.toList() }.map { it.path }
        val used = store.attachmentPaths() + waiting.map { File(it).canonicalPath }
        // A day of grace: a file being attached right now is not in either list yet.
        val unused = folder.walkTopDown().filter { it.isFile && it.canonicalPath !in used && System.currentTimeMillis() - it.lastModified() > 86_400_000L }.toList()
        val lines = listOf("Conversations: ${size(total(getDatabasePath("blindpilot.db")))}", "Attachments: ${size(total(folder))}", "Attachments of deleted messages: ${size(unused.sumOf { it.length() })}",
            "On-device models: ${size(total(File(filesDir, "models")))}", "On-device agent and projects: ${size(total(File(filesDir, "agent")))}", "Temporary files: ${size(total(cacheDir))}")
        ui {
            AlertDialog.Builder(this).setTitle("Storage").setMessage(lines.joinToString("\n") + "\n\nDelete models in On-device models, and the agent in Coding agent, On this device.")
                .setPositiveButton("Clean up") { _, _ -> confirm("Delete the attachments of deleted messages and the temporary files? Conversations keep their attachments.") {
                    task("Cleaning up") { _ ->
                        unused.forEach { it.delete(); it.parentFile?.delete() }
                        cacheDir.listFiles().orEmpty().forEach { it.deleteRecursively() }
                        "Storage cleaned up"
                    }
                } }.setNegativeButton("Close", null).show()
        }
        "Storage measured"
    }

    private fun showAssistant() {
        AlertDialog.Builder(this).setTitle("Use as digital assistant").setMessage("In Android's settings, choose Digital assistant app, then BlindPilot. Android's assistant gesture or button then opens BlindPilot quick input. BlindPilot does not read your screen through it.")
            .setPositiveButton("Open settings") { _, _ -> try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } catch (_: ActivityNotFoundException) { say("This device has no assistant settings.") } }
            .setNegativeButton("Close", null).show()
    }

    private var projectToSave = ""
    @Suppress("DEPRECATION")
    internal fun pickProjectArchive() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")), REQUEST_PROJECT_IN)
    @Suppress("DEPRECATION")
    internal fun saveProjectArchive(name: String) {
        projectToSave = name
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip").putExtra(Intent.EXTRA_TITLE, "$name.zip"), REQUEST_PROJECT_OUT)
    }

    private fun showDiagnostics() {
        val log = controller.diagnostics.read()
        val body = TextView(this).apply {
            text = log.ifBlank { "No log entries yet." }; setTextIsSelectable(true); textSize = scaledTextSize(16f); setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        AlertDialog.Builder(this).setTitle("Diagnostics").setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copy(log.ifBlank { "No log entries yet." }, "Diagnostics log") }
            .setNegativeButton("Clear") { _, _ -> confirm("Clear the diagnostics log?") { controller.diagnostics.clear(); say("Diagnostics log cleared") } }
            .show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private val updater by lazy { Updater() }
    private fun appVersion() = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "0"

    /** [quiet] is the startup check: it says nothing unless an update exists. */
    private fun checkForUpdates(quiet: Boolean) {
        if (quiet) Thread {
            runCatching { updater.check(appVersion(), Cancellation()) }.getOrNull()?.let { release -> ui { say("BlindPilot ${release.version} is available."); offerUpdate(release) } }
        }.start()
        else task("Checking for updates") { cancel ->
            val release = updater.check(appVersion(), cancel)
            if (release == null) "BlindPilot ${appVersion()} is the latest version."
            else { ui { offerUpdate(release) }; "BlindPilot ${release.version} is available." }
        }
    }

    private fun offerUpdate(release: Release) {
        AlertDialog.Builder(this).setTitle("BlindPilot ${release.version} is available")
            .setMessage(release.notes.ifBlank { "No release notes." }.take(4000) + "\n\nYou have ${appVersion()}. Your accounts and conversations are kept.")
            .setPositiveButton("Download and install") { _, _ -> installUpdate(release) }
            .setNegativeButton("Not now", null).show()
    }

    private fun installUpdate(release: Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this).setTitle("Allow BlindPilot to install updates")
                .setMessage("Android asks once before an app may install its own updates. On the next screen, turn on Allow from this source, come back, and choose Check for updates again.")
                .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        val context = applicationContext
        task("Downloading BlindPilot ${release.version}. Choose Stop to cancel.") { cancel ->
            val apk = updater.download(release, File(cacheDir, "updates"), cancel, progress("Downloading update"))
            Updater.install(context, apk)
            "Download verified against its published checksum. Confirm the update when Android asks."
        }
    }

    private fun showUsage() {
        val account = currentAccount() ?: return say("Add an account first: open Menu, then Accounts.")
        task("Checking usage for ${account.name}") { cancel ->
            val report = UsageReport.fetch(account, cancel)
            ui { AlertDialog.Builder(this).setTitle("Usage report").setMessage(report).setPositiveButton("Close", null).show() }
            "Usage report ready"
        }
    }

    /** Plain-text totals for the current conversation, in the Usage report dialog's style. */
    private fun showConversationUsage() {
        val conversation = conversation() ?: return say("Open a conversation first.")
        val usage = controller.conversationUsage(conversation.id) ?: return say("No usage was reported for this conversation.")
        val numbers = java.text.NumberFormat.getIntegerInstance(java.util.Locale.US)
        val lines = mutableListOf("Conversation: ${conversation.title}")
        val tokens = listOfNotNull(
            usage.promptTokens?.let { "${numbers.format(it)} in" },
            usage.completionTokens?.let { "${numbers.format(it)} out" },
            usage.totalTokens?.let { "${numbers.format(it)} total" },
        )
        if (tokens.isNotEmpty()) lines += "Tokens: " + tokens.joinToString(", ")
        lines += "Turns: ${usage.turns}"
        usage.cost?.let { cost ->
            val amount = if (cost >= 0.01 || cost == 0.0) "\$%.2f".format(java.util.Locale.US, cost) else "\$%.4f".format(java.util.Locale.US, cost)
            lines += "Cost: $amount" + if (usage.costPartial) " (reported for ${usage.costTurns} of ${usage.turns} turns; the full cost may be higher)" else ""
        }
        AlertDialog.Builder(this).setTitle("Conversation usage").setMessage(lines.joinToString("\n")).setPositiveButton("Close", null).show()
    }

    /** Summarizes all but the newest messages into a new conversation. The original is not changed. */
    private fun compact(ready: (String) -> Unit = ::openConversation) {
        val source = conversation() ?: return say("Open a conversation first.")
        val complete = store.rows(source.id).filter { it.state == "complete" }
        if (complete.size <= COMPACT_KEEP) return say("This conversation is too short to compact.")
        val account = currentAccount() ?: return say("Add an account first: open Menu, then Accounts.")
        if (account.isAgent) return compose("/compact").also { say("The agent keeps this conversation in its session. Choose Send to compact it there.") }
        if (account.provider == "hermes") return say("Hermes keeps this conversation on its server. Shorten it there with a Hermes command.")
        val profile = currentProfile().copy(systemPrompt = "Summarize this conversation for continuation. Keep facts, names, decisions and open tasks; drop wording.",
            serverTools = emptyList(), streaming = false)
        val older = complete.dropLast(COMPACT_KEEP).joinToString("\n\n") { "${it.message.role}: ${it.message.content}" }
        val keep = complete.takeLast(COMPACT_KEEP)
        task("Compacting this conversation. The original stays unchanged.") { cancel ->
            val summary = controller.backend(account).generate(ChatRequest(account.copy(customBody = "{}"), profile, listOf(ChatMessage("user", older))), cancel) {}.trim()
            require(summary.isNotEmpty()) { "The summary came back empty. The original is unchanged." }
            val id = store.newConversation("${source.title} (compacted)", source.accountId, source.profileId)
            store.addMessage(id, ChatMessage("system", "Summary of the earlier conversation:\n\n$summary"))
            keep.forEach { store.addMessage(id, it.message) }
            ui { ready(id) }
            "Compacted conversation ready. The original is unchanged."
        }
    }

    /** A separate question about the conversation up to [row], to any account. No tools, nothing saved. */
    private fun askAside(row: MessageRow) {
        reloadAccounts()
        val choices = accounts.filter { it.provider !in setOf("hermes", "samsung") && !it.isAgent && it.model.isNotBlank() }
        if (choices.isEmpty()) return say("Add an account and choose its model first.")
        fun label(a: Account) = "${a.name}, ${modelName(a)}"
        val account = spinner(choices.map(::label), currentAccount()?.let(::label).orEmpty())
        val question = input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        val profile = currentProfile().copy(serverTools = emptyList())
        val history = rows.filter { it.id <= row.id && it.state == "complete" }.map { it.message.copy(attachments = emptyList()) }
        form("Ask aside", listOf(TextView(this).apply { text = "Asks about this conversation up to the chosen message. The answer uses no tools and is not saved; this conversation stays as it is." },
            labeled("Account and model", account), labeled("Question", question))) {
            val text = question.text.toString().trim()
            if (text.isEmpty()) return@form "Enter a question."
            if (controller.operationRunning) return@form "Another task is running. Choose Stop or wait for it to finish."
            val chosen = choices[account.selectedItemPosition].copy(customBody = "{}")
            task("Asking aside. Choose Stop to cancel.") { cancel ->
                val answer = controller.backend(chosen).generate(ChatRequest(chosen, profile, history + ChatMessage("user", text)), cancel) {}
                ui {
                    val body = TextView(this).apply { this.text = answer; setTextIsSelectable(true); textSize = scaledTextSize(18f); setPadding(dp(16), dp(8), dp(16), dp(8)) }
                    AlertDialog.Builder(this).setTitle("Aside answer").setView(ScrollView(this).apply { addView(body) })
                        .setPositiveButton("Close", null).setNeutralButton("Copy") { _, _ -> copy(answer, "Aside answer") }.show()
                }
                "Aside answer ready"
            }
            null
        }
    }

    private fun openFromIntent(intent: Intent?) {
        val id = intent?.getStringExtra(ChatController.EXTRA_CONVERSATION) ?: return
        intent.removeExtra(ChatController.EXTRA_CONVERSATION)
        if (store.conversation(id) != null && id != conversationId) openConversation(id)
    }

    // Documents

    @Suppress("DEPRECATION")
    private fun attachmentOptions() {
        pick("Add attachment", listOf("Choose file or photo", "Take a photo", "Paste from clipboard")) { choice ->
            when (choice) {
                0 -> pickAttachment()
                1 -> try {
                    startActivityForResult(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE), REQUEST_CAMERA)
                } catch (_: ActivityNotFoundException) { say("No camera app available.") }
                catch (_: SecurityException) { say("Camera access denied.") }
                else -> {
                    val clip = getSystemService(ClipboardManager::class.java).primaryClip
                    val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
                    val uri = item?.uri
                    when {
                        uri?.scheme == "content" -> attachDocument(uri)
                        !item?.text.isNullOrBlank() -> composer.text.insert(composer.selectionStart.coerceAtLeast(0), item!!.text)
                        else -> say("Copy text, an image or a file first.")
                    }
                }
            }
        }
    }

    private fun removeAttachments() {
        if (pending.isEmpty()) return say("No attachments.")
        val files = pending.toList()
        pick("Remove attachment", files.map { it.name } + "Remove all") { index ->
            if (index == files.size) pending.removeAll(files.toSet()) else pending.remove(files[index])
            refresh()
            say("Attachments remaining: ${pending.size}")
        }
    }

    private fun attachDocument(uri: Uri) {
        val chat = conversationId
        task("Adding attachment") { cancel ->
            val (name, size) = describe(uri)
            val limit = 25L * 1024 * 1024
            require(size <= limit) { "Attachments must be 25 MB or smaller." }
            val file = File(filesDir, "attachments/${UUID.randomUUID()}/content").apply { parentFile!!.mkdirs() }
            try {
                requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var bytes = 0L
                        while (true) {
                            cancel.check()
                            val n = input.read(buffer)
                            if (n < 0) break
                            bytes += n
                            require(bytes <= limit) { "Attachments must be 25 MB or smaller." }
                            output.write(buffer, 0, n)
                        }
                    }
                }
                cancel.check()
                val attachment = Attachment(name, contentResolver.getType(uri) ?: "application/octet-stream", file.canonicalPath)
                ui { if (chat == conversationId) { pending.add(attachment); refresh() } else file.delete() }
                "Attached $name"
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pickAttachment() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf", "text/*", "application/json")), REQUEST_ATTACH)

    @Deprecated("Framework Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        // Dictation results carry text extras, not a document Uri, so they are handled before the Uri check.
        if (requestCode == REQUEST_DICTATE) { onDictationResult(resultCode, data); return }
        if (requestCode == REQUEST_CAMERA && resultCode == RESULT_OK) {
            @Suppress("DEPRECATION")
            val photo = data?.extras?.get("data") as? android.graphics.Bitmap ?: return say("The camera returned no photo.")
            val chat = conversationId
            task("Adding photo") { cancel ->
                val file = File(filesDir, "attachments/${UUID.randomUUID()}/photo.jpg").apply { parentFile!!.mkdirs() }
                file.outputStream().use { check(photo.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it)) }
                cancel.check()
                ui { if (chat == conversationId) { pending.add(Attachment("photo.jpg", "image/jpeg", file.path)); refresh() } else file.delete() }
                "Photo attached"
            }
            return
        }
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQUEST_ATTACH -> attachDocument(uri)
            REQUEST_MODEL -> task("Importing model. Choose Stop to cancel.") { cancel -> "${models.import(uri, cancel, progress("Importing")).name} imported" }
            REQUEST_PROJECT_IN -> textPrompt("Project name", describe(uri).first.substringBeforeLast('.')) { name ->
                task("Importing $name") { cancel -> val count = requireNotNull(contentResolver.openInputStream(uri)).use { controller.localAgent.importProject(name, it, cancel) }; "$name imported with $count files" }
            }
            REQUEST_PROJECT_OUT -> { val name = projectToSave
                task("Exporting $name") { cancel -> val count = requireNotNull(contentResolver.openOutputStream(uri)).use { controller.localAgent.exportProject(name, it, cancel) }; "$name exported with $count files" }
            }
            REQUEST_EXPORT -> {
                val id = exportId
                val format = exportFormat
                task("Exporting conversation") { _ ->
                    val title = store.conversation(id)?.title.orEmpty()
                    val messages = store.messages(id)
                    val text = when (format) {
                        "html" -> Export.html(title, messages)
                        "txt" -> Export.plainText(title, messages)
                        else -> Export.markdown(title, messages)
                    }
                    contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
                    "Conversation exported"
                }
            }
        }
    }

    private fun describe(uri: Uri): Pair<String, Long> = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
        if (!it.moveToFirst()) null else it.getString(0).orEmpty().ifBlank { "attachment" } to (if (it.isNull(1)) 0L else it.getLong(1))
    } ?: ("attachment" to 0L)

    companion object {
        private const val REQUEST_ATTACH = 1
        private const val REQUEST_MODEL = 2
        private const val REQUEST_EXPORT = 3
        private const val REQUEST_DICTATE = 4
        private const val REQUEST_CAMERA = 5
        private const val REQUEST_PROJECT_IN = 6
        private const val REQUEST_PROJECT_OUT = 7
        private const val COMPACT_KEEP = 6
        /** Stored values and labels for the text size preference, in the same order. Default scales nothing. */
        private val TEXT_SIZE_VALUES = listOf("default", "larger", "largest")
        private val TEXT_SIZE_LABELS = listOf("Default", "Larger", "Largest")
        private val TEXT_SIZE_MULTIPLIERS = listOf(1.0f, 1.25f, 1.5f)
        /** Survives rotation; attachments wait here until sent. */
        private val attachmentsByChat = mutableMapOf<String, MutableList<Attachment>>()
        private val ACTION_IDS = listOf(R.id.item_action_0, R.id.item_action_1, R.id.item_action_2, R.id.item_action_3, R.id.item_action_4,
            R.id.item_action_5, R.id.item_action_6, R.id.item_action_7, R.id.item_action_8, R.id.item_action_9, R.id.item_action_10,
            R.id.item_action_11, R.id.item_action_12, R.id.item_action_13, R.id.item_action_14, R.id.item_action_15, R.id.item_action_16, R.id.item_action_17)
        private val MODEL_SORTS = listOf("A to Z", "Z to A", "Newest first", "Oldest first")
        private const val FAVOURITE_MODELS_KEY = "model_favourites"
        private const val RECENT_MODELS_KEY = "model_recents"
        private const val HIDDEN_MODELS_KEY = "model_hidden"
        const val SAMSUNG_PENDING = "Samsung Galaxy AI needs Samsung's partner SDK. Your registration is pending approval. This account type becomes available in an update after Samsung grants access."
        /** List id of the transient Thinking row; stored message ids are positive. */
        private const val THINKING_ROW = -1L
        /** List ids of the transient tool and subagent rows count down from here, one per activity. */
        private const val ACTIVITY_ROW_FIRST = -2L
        private val HELP = """
            BlindPilot chats with cloud AI services, a remote Hermes agent, and models that run on this tablet.

            Getting started: open Menu, then Accounts, and add an account. Choose a model with the Model button. Write in the Message field and choose Send.

            Model picker: favourite models are listed first, labelled favourite, then the models you used most recently, labelled recent, then all models in the chosen sort order. Long press a model, or use its actions with TalkBack, and choose Add to favourites, Remove from favourites, or Hide from the model list. Show hidden models appears when some are hidden.

            Reading answers: the Messages list shows a short preview of each message. Activate a message to read all of it, select text, copy, share, or open its links and code blocks.

            Message and conversation actions: with TalkBack or Backtalk, swipe up or down on a message or conversation to choose an action, then double tap. Your messages offer read all, copy, edit, edit and resend, resend, retry from here, save as prompt, new chat from here, ask aside, share, links, code blocks, and delete. Responses offer regenerate, retry from here, and edit in place of resend. Conversations offer open, rename, export, copy, and delete. Long press shows the same actions as a menu.

            Export and copy: Menu, Export conversation asks Markdown, Web page (HTML), or Plain text, then where to save. Menu, Copy conversation copies the whole conversation as plain text. Attachment names are listed in exports; attachment files are not included.

            Browse the whole conversation: Menu, Browse code blocks lists every code block; activating one copies it, and its actions offer Copy and Read. Menu, Browse links lists every link; activating one opens it, and its actions offer Open, Copy, and Copy as Markdown.

            Retry from here: on your message, or on a response (meaning your message before it), starts a new conversation titled with (retry), keeps the history before that message, and puts the message and its attachments back in the composer without sending.

            Saved prompts: Prompts lists your prompts in your order, with Insert, Edit, Move up, Move down, and Delete. Edit changes the title and text. The Save as prompt and send button next to Send asks for a title, saves the current message as a prompt, then sends it.

            Finding conversations: in Conversations, Filter matches the displayed rows. The Groups action adds a conversation to one or more groups. Show switches between all conversations, ungrouped conversations, and a group. Search messages searches all conversations.

            Jump and repeat: Menu, Jump to latest response moves to the newest response and reads its preview. Menu, Repeat last announcement speaks the current status again.

            Ollama: add an Ollama (local) account to chat with Ollama on this device or network, for example through Termux. The Base URL is editable and the API key is optional. Cleartext is allowed only to localhost and 127.0.0.1.

            Ask aside: a message action that asks a separate question about the conversation up to that message. Choose the account and model. It uses no tools, and neither the question nor the answer is saved.

            Compact conversation: in the Menu. Summarizes all but the newest six messages into a new conversation, so a long chat fits the model again. The original stays unchanged.

            Open chats: like tabs. Every conversation you open or start stays in Open chats until you close it. Each chat can work on its own answer while you read or write in another; when one finishes off screen, the status names it. Control+Tab and Control+Shift+Tab move to the next and previous open chat, Control+W closes the current one without deleting it, and the Open chats button lists them with Switch to and Close. Device control, on-device models, and Hermes run one at a time.

            Thinking: when a model shares its thinking, a Thinking row appears before the answer, says how many words it has, and opens to read or copy. It is said once when it starts, never read aloud as it streams, and it is not saved.

            Tools: when a response uses a tool or a subagent, one row per tool or subagent appears before the answer, with its name and whether it is running or done. Activate a row to read the tool name and its summary in full. A tool is announced once on the status line when it starts; the rows themselves are not saved.

            Speech output and events lets you choose screen reader announcements, Android text to speech or silence. Control+Space sends or stops the open chat. Live reading follows the open chat. Stop speech clears pending app speech. Sound packs lets you preview and assign tones for each event in three separate packs.

            Working sound: in Preferences, Working sound can play a short soft tone every 2 seconds or every 5 seconds while a request runs, so you know BlindPilot is still working. It is off by default and never speaks or changes the announcements.

            Diagnostics: Menu, Diagnostics shows the app log: when BlindPilot started and each status change, with secrets removed. Messages are not logged, but conversation titles, which start as the first line of your first message, can appear. Copy puts the log on the clipboard; Clear empties it after you confirm. The log keeps at most 256 KB, newest entries kept.

            Coding agent: Menu, Coding agent works with OpenCode 2, on a computer or on this device, and with Claude Code and Codex on this device. For a computer, set OPENCODE_SERVER_PASSWORD there, run opencode serve --hostname 0.0.0.0 --port 4096, then add an account of the type Coding agent on a computer. For this device, open Menu, Coding agent, On this device; setup downloads Linux and OpenCode. Then connect a model provider under Model providers. Each chat is one session. The agent asks before it runs a command, changes a file, or uses a folder outside the project: Allow once, Always allow, or Deny. Denying ends the turn. The menu also has sessions, changed files in words, project files, commands, a shell command, agents such as plan and build, and MCP servers. Opening a session that is still working follows it here; Stop ends the following, and Stop its work in the session's actions ends the work. Terminal opens a shell: type a command and choose Send. Output is read when it pauses, and Keys sends keys such as Tab. Open a web page the project serves asks for its port and opens your browser. Some model providers can sign in with the browser instead of a key. Install Claude Code or Codex under On this device, then choose Sign in. The on-device agent runs with BlindPilot's own permissions, so read its requests.

            Sending while a chat works: the message is queued and sent after the current answer. Preferences can change that to stop the answer and send, or not to send. If the answer fails or you stop it, queued messages are marked not sent; choose Resend on them.

            Automatic compact: Preferences can compact a long chat before your next message is sent. The original conversation stays.

            Task status: in the Menu, says what each running chat is doing, for how long, and when it last reported something. After two minutes of silence BlindPilot says so once.

            Voice conversation: in the Menu. Speak, and the message is sent at once; the answer is read with Android text to speech, then BlindPilot listens again. Stop, or going back from the listening screen, ends it.

            Digital assistant: Menu, Use as digital assistant explains how to open quick input with Android's assistant gesture.

            Storage: in the Menu, shows what uses space and deletes attachments of deleted messages and temporary files.

            Pull request status: an action on messages with a GitHub pull request link. It reads the state and checks of public pull requests.

            Stop ends this chat's task. While tasks run, a notification offers Stop for all of them. Failed connections and busy services are retried at most twice, never after the answer has started.

            Preferences: in the Menu. Read back each message when it is sent, sounds for sent, answered and failed, a notification when a task finishes while BlindPilot is in the background, checking for updates at startup, Enter sends the message (hardware keyboard), and Vibrate on send and completion.

            Updates: Menu, Check for updates, downloads the new version, checks it against the published SHA-256, and hands it to Android to install. Your accounts and conversations are kept. Usage report, in the Menu, shows an OpenRouter account's usage and balance. Conversation usage, also in the Menu, appears when the provider reported usage for a turn in the current conversation, and shows that conversation's total tokens and cost; nothing is estimated, so a provider that reports no usage shows nothing.

            On-device models: open Menu, then On-device models, to import a GGUF file or download one with its SHA-256 checksum. These models work offline.

            Device assistance: turn on BlindPilot device assistance in Android Accessibility settings, then check Let the model operate this device before sending. You approve every action. Your screen reader stays on.

            Reporting a problem: open Menu, then Report an issue on GitHub, and type a title and a description. Open GitHub shows GitHub's new issue page with both filled in and your BlindPilot version and device added. Sign in on GitHub and press Create.

            Dictate: the Dictate button under the Message field opens Android's speech recognition. Speak, and the words are added to the end of whatever is already in the field; nothing is sent until you choose Send. The recognition app handles the microphone, so BlindPilot needs no audio permission. If no speech recognition app is installed, BlindPilot says so and the field is unchanged.

            Quote in new message: a message action for your messages and responses. It puts the message in the Message field as plain text with every line starting with "> ", followed by a blank line, and moves focus there so you can add your reply and send.

            Keyboard: Control+Enter sends. In Preferences, Enter sends the message (hardware keyboard) makes a plain Enter in the Message field send too; while it is on, Enter does not insert a new line, and Shift+Enter does. Control+N or Control+T starts a new chat. Control+Tab and Control+Shift+Tab switch open chats. Control+W closes the current chat. Control+L lists conversations. Control+M opens the menu. Control+R jumps to the latest response. Control+Shift+R repeats the last announcement. Escape stops this chat's task.
        """.trimIndent()
    }
}

/**
 * Pure ordering and persistence logic for the model picker's favourite and recent groups.
 * Kept free of Android types so it can be unit tested directly. Lists are stored in
 * SharedPreferences as newline-joined model IDs (model IDs never contain newlines).
 */
object ModelPickerGroups {
    const val GROUP_FAVOURITE = "favourite"
    const val GROUP_RECENT = "recent"
    const val GROUP_ALL = ""
    const val MAX_RECENTS = 5

    data class Entry(val model: String, val group: String)

    /**
     * Favourites first (in stored favourite order), then recents (most recent first,
     * excluding favourites), then the remaining [models] in their given order.
     * Models not in [models] are dropped, and no model appears twice.
     */
    fun arrange(models: List<String>, favourites: List<String>, recents: List<String>): List<Entry> {
        val available = models.toSet()
        val favouriteGroup = favourites.filter { it in available }.distinct()
        val recentGroup = recents.filter { it in available && it !in favouriteGroup }.distinct().take(MAX_RECENTS)
        val placed = favouriteGroup.toSet() + recentGroup.toSet()
        return favouriteGroup.map { Entry(it, GROUP_FAVOURITE) } +
            recentGroup.map { Entry(it, GROUP_RECENT) } +
            models.filter { it !in placed }.map { Entry(it, GROUP_ALL) }
    }

    /** Adds [model] to [favourites], or removes it when already present. */
    fun toggleFavourite(favourites: List<String>, model: String): List<String> =
        if (model in favourites) favourites - model else favourites + model

    /** Puts [model] first in [recents], deduplicated and capped at [MAX_RECENTS]. */
    fun recordRecent(recents: List<String>, model: String, max: Int = MAX_RECENTS): List<String> =
        (listOf(model) + recents.filter { it != model }).take(max)

    fun encode(models: List<String>): String = models.joinToString("\n")

    fun decode(raw: String): List<String> = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
