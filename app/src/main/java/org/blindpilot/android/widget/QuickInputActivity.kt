package org.blindpilot.android.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.blindpilot.android.ChatController
import org.blindpilot.android.MainActivity
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.ChatMessage
import org.blindpilot.android.core.ChatRequest
import org.blindpilot.android.core.Profile
import java.io.File

/**
 * The screen the home-screen quick-input widget opens. All interaction lives
 * here, in native Views with labels, never in the widget's RemoteViews.
 *
 * Send goes through the same path as the main screen: a new conversation in
 * the Store, then [ChatController.send], which runs the generation, saves the
 * reply in that conversation and posts the app's finished-task notification
 * when BlindPilot is not in the foreground. This screen then opens
 * MainActivity on the new conversation, where the reply lands.
 *
 * There is no Dictate button: the app has no RecognizerIntent flow to reuse,
 * and dictation already reaches this screen the same way it reaches the main
 * composer, through the keyboard into the labelled message field.
 */
class QuickInputActivity : Activity() {
    private lateinit var controller: ChatController
    private lateinit var accountLine: TextView
    private lateinit var statusView: TextView
    private lateinit var composer: EditText
    private lateinit var sendButton: Button
    private var account: Account? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ChatController.get(this)
        title = "BlindPilot quick input"
        setContentView(layout())
        refreshAccount()
        composer.requestFocus()
    }

    private fun layout(): View {
        val pad = dp(12)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); fitsSystemWindows = true }
        root.addView(TextView(this).apply { text = "BlindPilot quick input"; textSize = 20f; isAccessibilityHeading = true })
        accountLine = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        root.addView(accountLine)
        composer = EditText(this).apply {
            hint = "Message"; minLines = 2; maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        root.addView(labeled("Message", composer))
        statusView = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; setPadding(0, dp(4), 0, dp(4)) }
        root.addView(statusView)
        sendButton = button("Send") { send() }
        root.addView(row(sendButton, button("Cancel") { finish() }))
        return root
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }
    private fun labeled(label: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (field.id == View.NO_ID) field.id = View.generateViewId()
        addView(TextView(context).apply { text = label; labelFor = field.id })
        addView(field)
    }

    /** Mirrors MainActivity's current account: the open chat's account is not
     * relevant here, so the saved default wins, else the first account. */
    private fun refreshAccount() {
        val accounts = controller.store.accounts()
        val id = controller.preferences.getString("account", "")
        account = accounts.find { it.id == id } ?: accounts.firstOrNull()
        val current = account
        when {
            current == null -> {
                accountLine.text = "No account is set up yet. Open BlindPilot and add an account before using quick input."
                sendButton.isEnabled = false
            }
            current.model.isBlank() && current.provider != "hermes" -> {
                accountLine.text = "Account: ${current.name}. No model is chosen yet, so sending is unavailable. Open BlindPilot and choose a model first."
                sendButton.isEnabled = false
            }
            else -> {
                accountLine.text = "Account: ${current.name}. Model: ${modelName(current).ifBlank { "not chosen" }}."
                sendButton.isEnabled = true
            }
        }
    }

    private fun modelName(account: Account) = if (account.provider == "local") File(account.model).name else account.model

    /** Mirrors MainActivity's current profile: saved default, else the first.
     * ChatController creates a default profile on first run, so one exists. */
    private fun currentProfile(): Profile {
        val all = controller.store.profiles()
        val id = controller.preferences.getString("profile", "")
        return all.find { it.id == id } ?: all.first()
    }

    private fun say(message: String) { statusView.text = message }

    private fun send() {
        val text = composer.text.toString().trim()
        if (text.isEmpty()) { say("Write a message first."); composer.requestFocus(); return }
        val current = account ?: run { say("Add an account in BlindPilot first."); return }
        if (current.model.isBlank() && current.provider != "hermes") { say("Choose a model in BlindPilot first."); return }
        val store = controller.store
        val profile = currentProfile()
        val id = store.newConversation(text.lineSequence().first().take(60).ifBlank { "Quick input" }, current.id, profile.id)
        val request = ChatRequest(current, profile, listOf(ChatMessage("user", text)))
        try {
            controller.send(id, request, deviceActions = false)
        } catch (e: Exception) {
            // The send never started, so do not leave an empty conversation
            // behind. The text stays in the field to fix and retry.
            store.deleteConversation(id)
            say(ChatController.safeError(e))
            return
        }
        // Same read-back confirmation as the main screen's send.
        if (controller.preferences.getBoolean(ChatController.PREF_READ_BACK, true)) controller.updateStatus("Sent: " + text.take(300))
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(ChatController.EXTRA_CONVERSATION, id)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}
