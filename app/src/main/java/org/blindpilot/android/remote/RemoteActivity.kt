package org.blindpilot.android.remote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.blindpilot.android.AppTheme
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Remote conversations: drive another computer's BlindPilot (signed in to
 * the same Brynify account) from this device. Native Views only, every
 * control labelled, every state also present as text. The protocol and
 * watch merging live in [BrynifyClient] and [RemoteConversation]; this
 * activity is the screen and the watch loop.
 */
class RemoteActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private lateinit var statusView: TextView
    private lateinit var signInBox: LinearLayout
    private lateinit var userField: EditText
    private lateinit var passwordField: EditText
    private lateinit var deviceSpinner: Spinner
    private lateinit var conversationList: ListView
    private lateinit var messagesView: TextView
    private lateinit var composer: EditText

    private var client: BrynifyClient? = null
    private var devices: List<Map<String, Any>> = emptyList()
    private var conversations: List<JSONObject> = emptyList()
    private var device: Map<String, Any>? = null
    private var remote: RemoteConversation? = null
    private var shownPromptRound: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.apply(this)
        setContentView(layout())
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val token = prefs.getString("brynify_token", "").orEmpty()
        if (token.isNotEmpty()) {
            client = BrynifyClient(token = token)
            signInBox.visibility = View.GONE
            refreshDevices()
        } else {
            say("Sign in with your Brynify account, the same one your computers use.")
        }
    }

    override fun onDestroy() {
        cancelled.set(true)
        generation.incrementAndGet()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun layout(): View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        statusView = TextView(this).apply { text = " " }
        root.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        signInBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        userField = input("", label = "Brynify username")
        passwordField = input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, label = "Brynify password")
        signInBox.addView(labeled("Username", userField))
        signInBox.addView(labeled("Password", passwordField))
        signInBox.addView(row(button("Sign in") { signIn() }, button("Sign out") { signOut() }))
        root.addView(signInBox)

        deviceSpinner = Spinner(this).apply { contentDescription = "Computer" }
        deviceSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in devices.indices) selectDevice(devices[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        root.addView(
            row(
                labeled("Computer", deviceSpinner),
                button("Refresh computers") { refreshDevices() },
            )
        )

        conversationList = ListView(this).apply {
            contentDescription = "Conversations on that computer"
            adapter = ArrayAdapter(this@RemoteActivity, android.R.layout.simple_list_item_1, mutableListOf<String>())
            setOnItemClickListener { _, _, position, _ ->
                conversations.getOrNull(position)?.optString("id")?.takeIf { it.isNotEmpty() }?.let { openConversation(it) }
            }
        }
        root.addView(conversationList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        messagesView = TextView(this).apply {
            contentDescription = "Messages"
            setTextIsSelectable(true)
            textSize = 16f
        }
        val scroll = ScrollView(this).apply { addView(messagesView) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f))

        composer = input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, label = "Message to send there")
        composer.apply { minLines = 2; contentDescription = "Message to send there" }
        root.addView(composer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(
            row(
                button("Send there") { sendMessage() },
                button("Stop there") { stopThere() },
                button("New conversation there") { newConversation() },
            )
        )
        return root
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for (view in views) addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun labeled(label: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(this@RemoteActivity).apply { text = label })
        addView(field)
    }

    private fun input(value: String, type: Int = InputType.TYPE_CLASS_TEXT, label: String = "") = EditText(this).apply {
        setText(value)
        inputType = type
        if (label.isNotEmpty()) contentDescription = label
    }

    private fun say(message: String) {
        main.post { if (!isFinishing) statusView.text = message }
    }

    // -- sign-in -----------------------------------------------------------------

    private fun signIn() {
        val user = userField.text.toString().trim()
        val password = passwordField.text.toString()
        if (user.isEmpty() || password.isEmpty()) {
            say("Type your Brynify username and password first.")
            return
        }
        val fresh = BrynifyClient()
        client = fresh
        executor.execute {
            val result = fresh.login(user, password)
            if (result.ok) {
                getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                    .putString("brynify_token", fresh.token)
                    .putString("brynify_username", user)
                    .apply()
                main.post {
                    signInBox.visibility = View.GONE
                    say("Signed in to Brynify as $user.")
                }
                refreshDevices()
            } else {
                say("Sign-in failed. ${result.error}")
            }
        }
    }

    private fun signOut() {
        val bry = client ?: return
        executor.execute {
            bry.logout()
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .remove("brynify_token")
                .remove("brynify_username")
                .apply()
            client = null
            generation.incrementAndGet()
            remote = null
            main.post {
                signInBox.visibility = View.VISIBLE
                say("Signed out of Brynify.")
            }
        }
    }

    // -- devices and conversations -------------------------------------------------

    private fun refreshDevices() {
        val bry = client ?: return say("Sign in first.")
        executor.execute {
            val result = bry.devices()
            if (!result.ok) {
                say("Computers: ${result.error}")
                return@execute
            }
            devices = RemoteConversation.parseDevices(result.data)
            val labels = devices.map { dev ->
                buildString {
                    append(dev["name"] as String)
                    val platform = dev["platform"] as String
                    if (platform.isNotEmpty()) append(" ($platform)")
                    if (dev["online"] != true) append(" offline")
                    if (dev["shared"] == true) append(", shared as ${dev["access"]}")
                    if (dev["this_device"] == true) append(", this device")
                }
            }
            main.post {
                deviceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                val pick = devices.indexOfFirst { it["this_device"] != true }
                    .takeIf { it >= 0 } ?: devices.indexOfFirst { it["this_device"] == true }
                if (pick >= 0) deviceSpinner.setSelection(pick)
                say("${devices.size} computer(s) on this account.")
            }
        }
    }

    private fun selectDevice(dev: Map<String, Any>) {
        device = dev
        remote = null
        generation.incrementAndGet()
        main.post {
            @Suppress("UNCHECKED_CAST")
            (conversationList.adapter as? ArrayAdapter<String>)?.clear()
        }
        val bry = client ?: return
        executor.execute {
            val result = ask(bry, dev, BrynifyClient.ACTION_LIST, JSONObject())
            if (!result.ok) {
                say("Conversations there: ${result.error}")
                return@execute
            }
            conversations = RemoteConversation.parseConversations(result.data)
            main.post {
                @Suppress("UNCHECKED_CAST")
                val adapter = conversationList.adapter as ArrayAdapter<String>
                adapter.clear()
                for (entry in conversations) {
                    val label = entry.optString("title").ifEmpty { entry.optString("id") }
                    adapter.add(if (entry.optBoolean("running")) "$label (working)" else label)
                }
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun ask(bry: BrynifyClient, dev: Map<String, Any>, action: String, data: JSONObject, timeoutSec: Int = 30): BrynifyClient.Result =
        bry.ask(
            dev["id"] as String, action, data,
            timeoutSec = timeoutSec,
            owner = dev["owner"] as? String ?: "",
            cancelled = { cancelled.get() },
        )

    // -- watching -----------------------------------------------------------------------

    private fun openConversation(conversationId: String) {
        val bry = client ?: return say("Sign in first.")
        val dev = device ?: return say("Choose a computer first.")
        val gen = generation.incrementAndGet()
        val state = RemoteConversation(conversationId)
        remote = state
        shownPromptRound = -1
        say("Opening that conversation…")
        executor.execute {
            while (!cancelled.get() && generation.get() == gen) {
                val result = ask(
                    bry, dev, BrynifyClient.ACTION_WATCH,
                    JSONObject()
                        .put("conversation", conversationId)
                        .put("from", state.fromJson())
                        .put("wait", BrynifyClient.WATCH_HOLD_SEC),
                    timeoutSec = BrynifyClient.ASK_TIMEOUT_SEC,
                )
                if (cancelled.get() || generation.get() != gen) return@execute
                if (!result.ok) {
                    if (result.signedOut) {
                        say("Brynify sign-in expired. Sign in again.")
                        return@execute
                    }
                    say("Watching there: ${result.error}")
                    try {
                        Thread.sleep(3000)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                    continue
                }
                val reply = result.data ?: JSONObject()
                state.applyWatch(reply)
                main.post { render() }
                if (reply.optBoolean("hasMore")) continue
                val waiting = state.prompt
                if (waiting != null && state.promptRound != shownPromptRound) {
                    shownPromptRound = state.promptRound
                    answerPrompt(conversationId, waiting)
                }
            }
        }
    }

    private fun render() {
        val state = remote ?: return
        val lines = mutableListOf<String>()
        for (message in state.messages) {
            val who = when (message.role) {
                "user" -> "You"
                "assistant" -> message.name.ifEmpty { "Assistant" }
                "tool" -> message.name.ifEmpty { "Tool" }
                "system" -> "System"
                else -> message.role
            }
            var content = message.content
            if (message.cut) content += "\n[Part of this message is on that computer; the whole thing is not shown here.]"
            lines += if (content.isEmpty()) "$who:" else "$who: $content"
        }
        if (state.streamText.isNotEmpty()) lines += "Assistant (streaming): ${state.streamText}"
        messagesView.text = lines.joinToString("\n\n")
        val bits = mutableListOf(state.title.ifEmpty { state.conversationId })
        if (state.folder.isNotEmpty()) bits += state.folder
        if (state.model.isNotEmpty()) bits += state.model
        bits += if (state.running) "working" else state.status.ifEmpty { "ready" }
        if (state.runningTool.isNotEmpty()) bits += state.runningTool
        if (state.outcome.isNotEmpty()) bits += state.outcome
        if (state.error.isNotEmpty()) bits += state.error
        statusView.text = bits.joinToString(", ")
    }

    // -- prompts waiting over there -------------------------------------------------

    /** Shows a prompt that arrived there, here. Answers are sent from the
     * dialog's own buttons, on a background thread, never by blocking. */
    private fun answerPrompt(conversationId: String, prompt: JSONObject) {
        main.post { showPromptDialog(conversationId, prompt) }
    }

    private fun sendAnswer(conversationId: String, payload: JSONObject) {
        val bry = client ?: return
        val dev = device ?: return
        executor.execute {
            val body = JSONObject().put("conversation", conversationId)
            for (key in payload.keys()) body.put(key, payload.get(key))
            val result = ask(bry, dev, BrynifyClient.ACTION_ANSWER, body)
            if (!result.ok) say("Answering there: ${result.error}")
        }
    }

    private fun showPromptDialog(conversationId: String, prompt: JSONObject) {
        when (prompt.optString("kind")) {
            "question" -> askQuestion(conversationId, prompt, 0, JSONArray())
            "permission" -> askPermission(conversationId, prompt)
        }
    }

    private fun askQuestion(conversationId: String, prompt: JSONObject, index: Int, groups: JSONArray) {
        val questions = prompt.optJSONArray("questions") ?: return
        if (index >= questions.length()) {
            sendAnswer(conversationId, JSONObject().put("answers", groups))
            return
        }
        val question = questions.optJSONObject(index) ?: JSONObject()
        val options = question.optJSONArray("options") ?: JSONArray()
        val labels = List(options.length()) { options.optJSONObject(it)?.optString("label").orEmpty() }
        val multi = question.optBoolean("multiSelect")
        val custom = EditText(this).apply {
            hint = "Or type your own answer"
            contentDescription = "Custom answer"
        }
        val checked = BooleanArray(labels.size)
        var singlePick = -1
        val builder = AlertDialog.Builder(this)
            .setTitle(question.optString("header").ifEmpty { "Question there" })
            .setMessage(question.optString("question"))
            .setCancelable(false)
            .setView(custom)
        if (multi) {
            builder.setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked -> checked[which] = isChecked }
        } else {
            builder.setSingleChoiceItems(labels.toTypedArray(), -1) { _, which -> singlePick = which }
        }
        builder.setPositiveButton("Answer") { _, _ ->
            val group = JSONArray()
            if (multi) {
                labels.forEachIndexed { i, label -> if (checked[i]) group.put(label) }
            } else if (singlePick >= 0) {
                group.put(labels[singlePick])
            }
            val typed = custom.text.toString().trim()
            if (typed.isNotEmpty()) group.put(typed)
            groups.put(group)
            askQuestion(conversationId, prompt, index + 1, groups)
        }
        builder.setNegativeButton("Leave it there", null)
        builder.show()
    }

    private fun askPermission(conversationId: String, prompt: JSONObject) {
        val plan = prompt.optBoolean("plan")
        val reason = EditText(this).apply {
            hint = "Reason, if you deny (optional)"
            contentDescription = "Reason"
        }
        val extras = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun pick(choice: String) {
            val payload = JSONObject().put("choice", choice)
            val why = reason.text.toString().trim()
            if (why.isNotEmpty()) payload.put("reason", why)
            sendAnswer(conversationId, payload)
        }
        fun extraButton(label: String, choice: String) {
            extras.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { pick(choice) }
            })
        }
        if (!plan) {
            if (prompt.optBoolean("offer_session")) extraButton("Allow for this session", "allow_session")
            if (prompt.optBoolean("always")) extraButton("Always allow", "always")
        } else if (prompt.optString("backend") == "codex") {
            extraButton("Approve, in a new conversation", "approve_fresh")
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(reason)
            if (extras.childCount > 0) addView(extras)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Another computer is asking")
            .setMessage(prompt.optString("text"))
            .setView(content)
            .setCancelable(false)
        if (plan) {
            builder.setPositiveButton("Approve, accept edits") { _, _ -> pick("approve") }
            builder.setNeutralButton("Keep planning") { _, _ -> pick("deny") }
        } else {
            builder.setPositiveButton("Allow") { _, _ -> pick("allow") }
            builder.setNeutralButton("Deny") { _, _ -> pick("deny") }
        }
        builder.setNegativeButton("Leave it there", null)
        builder.show()
    }

    // -- sending ------------------------------------------------------------------------

    private fun sendMessage() {
        val state = remote ?: return say("Open a conversation there first.")
        val text = composer.text.toString().trim()
        if (text.isEmpty()) return say("Type a message first.")
        composer.setText("")
        val bry = client ?: return
        val dev = device ?: return
        executor.execute {
            val result = ask(
                bry, dev, BrynifyClient.ACTION_SEND,
                JSONObject().put("conversation", state.conversationId).put("text", text),
            )
            say(if (result.ok) "Sent there." else "Sending there failed. ${result.error}")
        }
    }

    private fun stopThere() {
        val state = remote ?: return say("Open a conversation there first.")
        val bry = client ?: return
        val dev = device ?: return
        executor.execute {
            val result = ask(
                bry, dev, BrynifyClient.ACTION_STOP,
                JSONObject().put("conversation", state.conversationId),
            )
            say(if (result.ok) "Stopped there." else "Stopping there failed. ${result.error}")
        }
    }

    private fun newConversation() {
        val bry = client ?: return say("Sign in first.")
        val dev = device ?: return say("Choose a computer first.")
        val titleField = input("", label = "Title")
        val folderField = input("", label = "Folder")
        AlertDialog.Builder(this)
            .setTitle("New conversation there")
            .setView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(labeled("Title (may be blank)", titleField))
                    addView(labeled("Folder on that computer (blank: its usual projects folder)", folderField))
                }
            )
            .setPositiveButton("Start it there") { _, _ ->
                val title = titleField.text.toString().trim()
                val folder = folderField.text.toString().trim()
                executor.execute {
                    val result = ask(
                        bry, dev, BrynifyClient.ACTION_NEW,
                        JSONObject().put("title", title).put("folder", folder),
                    )
                    if (!result.ok) {
                        say("New conversation there: ${result.error}")
                        return@execute
                    }
                    say("New conversation started there.")
                    val newId = result.data?.optString("conversation").orEmpty()
                    if (newId.isNotEmpty()) {
                        main.post { openConversation(newId) }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .setCancelable(false)
            .show()
    }
}
