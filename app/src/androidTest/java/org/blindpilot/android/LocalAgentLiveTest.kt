package org.blindpilot.android

import android.app.UiAutomation
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.blindpilot.android.core.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Installs the on-device agent and drives real turns, answering on the real question screen.
 * Pass -e agent true. The model is a test server on port 4199 of the computer: adb reverse tcp:4199 tcp:4199.
 */
@RunWith(AndroidJUnit4::class)
class LocalAgentLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    // The user's screen reader stays on, and buttons are pressed the way it presses them.
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val controller = ChatController.get(instrumentation.targetContext)
    private fun note(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$text\n") })

    @Test fun installsAndAsksBeforeActing() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("agent") == "true")
        val agent = controller.localAgent
        val started = System.currentTimeMillis()
        note("Set up OpenCode " + agent.setUp(Cancellation(), ::note) { _, _ -> } + " in ${(System.currentTimeMillis() - started) / 1000} s")
        File(instrumentation.targetContext.filesDir, "agent/home/.config/opencode").apply { mkdirs() }.resolve("opencode.json").writeText(
            """{"provider":{"fake":{"npm":"@ai-sdk/openai-compatible","name":"Fake","options":{"baseURL":"http://127.0.0.1:4199/v1","apiKey":"x"},"models":{"m":{"name":"M","tool_call":true,"limit":{"context":100000,"output":4000}}}}},"model":"fake/m"}""")
        agent.stop()
        val project = "live test"
        if (project in agent.projects()) agent.deleteProject(project)
        agent.newProject(project)
        val account = Account(name = "Live", provider = Account.LOCAL_AGENT, directory = "/workspace/$project")
        val previous = controller.preferences.getString("conversation", "")
        val chat = controller.store.newConversation("Agent live test", account.id, "")
        controller.preferences.edit().putString("conversation", chat).commit()
        fun turn(prompt: String, vararg answers: String): String {
            controller.send(chat, ChatRequest(account, Profile(), listOf(ChatMessage("user", prompt))), deviceActions = false)
            for (answer in answers) {
                fun button() = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(answer)?.firstOrNull { it.isClickable && it.text?.toString() == answer }
                val limit = System.currentTimeMillis() + 60_000
                while (button() == null && controller.running(chat) && System.currentTimeMillis() < limit) Thread.sleep(200)
                val button = button() ?: error("No button $answer. ${controller.status}")
                note("Question: ${controller.pending?.text}")
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            val deadline = System.currentTimeMillis() + 60_000
            while (controller.running(chat) && System.currentTimeMillis() < deadline) Thread.sleep(100)
            return controller.store.rows(chat).last().let { "${it.state}: ${it.message.content}" }.also { note("$prompt gave $it, tools ${controller.activities(chat)?.second?.map { t -> t.name }}") }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue(turn("Hello").startsWith("complete"))
                assertTrue(turn("RUNSHELL", "Allow once").startsWith("complete"))
                assertTrue(turn("WRITE", "Deny").contains("you did not allow"))
                val file = File(agent.workspace, "$project/new.txt")
                assertFalse(file.exists())
                assertTrue(turn("WRITE", "Allow once").startsWith("complete"))
                assertEquals("new line\n", file.readText())
                assertTrue(turn("ASKME", "Red: warm").startsWith("complete"))
                val backend = controller.agent(account)
                val session = controller.agentSession(chat, account)
                assertTrue(backend.sessions(account, Cancellation()).any { it.id == session })
                note("History ${backend.history(account, session, Cancellation()).size}, files ${backend.files(account, "", Cancellation())}, models ${backend.models(account, Cancellation()).take(8)}")
                assertTrue(backend.shell(account, session, "git --version", Cancellation()).contains("git version"))
            }
        } finally {
            agent.stop(); agent.deleteProject(project)
            controller.store.deleteConversation(chat)
            controller.preferences.edit().putString("conversation", previous).commit()
        }
    }
}
