package org.blindpilot.android.agent

import org.blindpilot.android.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Messages copied in shape from Claude Code 2.1.357 and Codex 0.180.0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CliAgentsTest {
    /** A program that answers each line it reads with the lines [reply] gives, until its input ends. */
    private class Script(val reply: (JSONObject) -> List<String>) : Process() {
        val received = CopyOnWriteArrayList<JSONObject>()
        private val ended = CountDownLatch(1)
        private val stdin = PipedOutputStream(); private val stdout = PipedInputStream(1 shl 16)
        private val input = PipedInputStream(stdin, 1 shl 16); private val output = PipedOutputStream(stdout)
        init {
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching { input.bufferedReader().forEachLine { line -> JSONObject(line).let { received += it; reply(it) }.forEach { output.write((it + "\n").toByteArray()); output.flush() } } }
                output.close(); ended.countDown()
            }
        }
        override fun getOutputStream(): OutputStream = stdin
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = "".byteInputStream()
        override fun waitFor(): Int { ended.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit) = ended.await(timeout, unit)
        override fun exitValue() = if (ended.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() { runCatching { output.close() }; ended.countDown() }
    }
    private var arguments = emptyList<String>()
    private var folder = ""
    private var variables = emptyMap<String, String>()
    private var session: String? = null
    private lateinit var script: Script
    private fun launcher(reply: (JSONObject) -> List<String>): AgentLauncher = { place, args, extra -> folder = place; arguments = args; variables = extra; Script(reply).also { script = it } }
    private fun request(provider: String, text: String = "Hi", session: String = "", ask: Boolean = true, earlier: List<ChatMessage> = emptyList(), key: String = "") =
        ChatRequest(Account(provider = provider, sessionId = session, directory = "/workspace/app", askFirst = ask, apiKey = key), Profile(systemPrompt = "Be brief."), earlier + ChatMessage("user", text))

    // Claude Code

    private fun claude(vararg after: String, onUser: List<String>, question: (AgentQuestion) -> String? = { null }) = ClaudeBackend(question, { session = it }, launch = launcher {
        when (it.getString("type")) { "user" -> onUser; "control_response" -> after.toList(); else -> emptyList() }
    })
    private val init = """{"type":"system","subtype":"init","session_id":"s1"}"""
    private fun delta(text: String, parent: String = "null") = """{"type":"stream_event","parent_tool_use_id":$parent,"event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"$text"}}}"""
    private val success = """{"type":"result","subtype":"success","is_error":false,"result":"Hello","usage":{"input_tokens":3,"cache_read_input_tokens":7,"output_tokens":2}}"""
    private fun tool(name: String, input: String) = """{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"$name","input":$input}}"""
    private fun Script.permission() = received.single { it.getString("type") == "control_response" }.getJSONObject("response").getJSONObject("response")

    @Test fun claudeAnswersAndKeepsItsSessionAndFolder() {
        val events = mutableListOf<GenerationEvent>()
        val text = claude(onUser = listOf("not json", init, delta("other", "\"t1\""), delta("Hel"), delta("lo"),
            """{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"ls"}}]}}""",
            """{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"a.py"}]}}""", success))
            .generate(request(Account.CLAUDE_AGENT, earlier = listOf(ChatMessage("user", "Earlier words")), key = "k"), Cancellation()) { events += it }
        assertEquals("Hello", text)
        assertEquals("s1 /workspace/app", session)
        assertEquals("/workspace/app", folder)
        assertEquals(mapOf("ANTHROPIC_API_KEY" to "k"), variables)
        assertEquals("ls\na.py", events.last { it.toolDone }.toolSummary)
        assertEquals(TurnUsage(10, 2, 12), events.last { it.usage != null }.usage)
        // A project's own settings could allow tools without asking.
        assertEquals("user", arguments[arguments.indexOf("--setting-sources") + 1])
        assertFalse("--resume" in arguments)
        assertTrue(script.received[0].toString().contains("Earlier words"))
    }

    @Test fun claudeResumesInTheFolderOfTheSession() {
        claude(onUser = listOf(init, success)).generate(request(Account.CLAUDE_AGENT, session = "s1 /workspace/other", earlier = listOf(ChatMessage("user", "Earlier words"))), Cancellation()) {}
        assertEquals("s1", arguments[arguments.indexOf("--resume") + 1])
        assertEquals("/workspace/other", folder)
        assertFalse(script.received[0].toString().contains("Earlier words"))
        assertNull(session)
    }

    @Test fun claudeActsOnlyAfterPermission() {
        val edit = tool("Edit", """{"file_path":"/workspace/app/a.py","old_string":"old","new_string":"new"}""")
        var question: AgentQuestion? = null
        claude(success, onUser = listOf(init, edit), question = { question = it; "Allow once" }).generate(request(Account.CLAUDE_AGENT), Cancellation()) {}
        assertTrue(question!!.text, question!!.text.contains("/workspace/app/a.py") && question!!.text.contains("Removed: old\nAdded: new"))
        assertEquals("allow", script.permission().getString("behavior"))
        assertEquals("old", script.permission().getJSONObject("updatedInput").getString("old_string"))
        claude(success, onUser = listOf(init, edit)).generate(request(Account.CLAUDE_AGENT), Cancellation()) {}
        assertEquals("deny", script.permission().getString("behavior"))
    }

    @Test fun claudeQuestionsAreAskedEvenWithoutPermissionPrompts() {
        val ask = tool("AskUserQuestion", """{"questions":[{"question":"Colour?","options":[{"label":"Red","description":"warm"},{"label":"Blue"}],"multiSelect":false}]}""")
        claude(success, onUser = listOf(init, ask), question = { "Red: warm" }).generate(request(Account.CLAUDE_AGENT, ask = false), Cancellation()) {}
        assertEquals("Red", script.permission().getJSONObject("updatedInput").getJSONObject("answers").getString("Colour?"))
    }

    @Test fun claudeProblemsAreReported() {
        fun fail(result: String, session: String = "") = assertThrows(IllegalStateException::class.java) {
            claude(onUser = listOf("""{"type":"result","subtype":"error_during_execution","is_error":true,$result}""")).generate(request(Account.CLAUDE_AGENT, session = session), Cancellation()) {}
        }.message!!
        assertTrue(fail(""""result":"Not logged in. Please run /login"""").contains("Coding agent, Sign in"))
        assertTrue(fail(""""errors":["No conversation found with session ID: s1"]""", "s1 /workspace/app").contains("Send your message again"))
        assertEquals("", session)
    }

    @Test fun stoppingClaudeInterruptsIt() {
        val cancellation = Cancellation()
        val backend = ClaudeBackend(launch = launcher { if (it.getString("type") == "user") listOf(init, delta("Working")) else if (it.getString("type") == "control_request") listOf(success) else emptyList() })
        assertThrows(java.io.InterruptedIOException::class.java) { backend.generate(request(Account.CLAUDE_AGENT), cancellation) { if (it.text == "Working") cancellation.cancel() } }
        assertEquals("interrupt", script.received.last().getJSONObject("request").getString("subtype"))
    }

    // Codex

    private fun codex(vararg turn: String, account: String = """{"type":"apiKey"}""", question: (AgentQuestion) -> String? = { null }) = CodexBackend(question, { session = it }, launch = launcher {
        val id = it.opt("id")
        when (it.optString("method")) {
            "initialize", "model/list" -> listOf("""{"id":$id,"result":{"data":[{"id":"gpt","hidden":false},{"id":"old","hidden":true}]}}""")
            "account/read" -> listOf("""{"id":$id,"result":{"account":$account,"requiresOpenaiAuth":true}}""")
            "thread/start", "thread/resume" -> listOf("""{"id":$id,"result":{"thread":{"id":"t1"}}}""")
            "turn/start" -> listOf("""{"id":$id,"result":{"turn":{"id":"u1"}}}""", """{"method":"turn/started","params":{"threadId":"t1","turn":{"id":"u1"}}}""") + turn
            "" -> listOf(completed)
            else -> emptyList()
        }
    })
    private val completed = """{"method":"turn/completed","params":{"threadId":"t1","turn":{"id":"u1","status":"completed"}}}"""
    private fun Script.sent(method: String) = received.single { it.optString("method") == method }.getJSONObject("params")

    @Test fun codexAnswersWithoutTrustingTheProject() {
        val events = mutableListOf<GenerationEvent>()
        val usage = """{"method":"thread/tokenUsage/updated","params":{"threadId":"t1","tokenUsage":{"total":{"totalTokens":12},"last":{"inputTokens":10,"outputTokens":2}}}}"""
        val text = codex("""{"method":"item/agentMessage/delta","params":{"threadId":"other","delta":"not mine"}}""", """{"method":"item/agentMessage/delta","params":{"threadId":"t1","delta":"Hello"}}""",
            """{"method":"item/completed","params":{"threadId":"t1","item":{"id":"c","type":"commandExecution","command":"ls","aggregatedOutput":"a.py\n","exitCode":0,"status":"completed"}}}""", usage, usage, completed)
            .generate(request(Account.CODEX_AGENT), Cancellation()) { events += it }
        assertEquals("Hello", text)
        assertEquals("t1 /workspace/app", session)
        assertEquals("ls\na.py", events.last { it.toolDone }.toolSummary)
        assertEquals(TurnUsage(10, 2, 12), events.last { it.usage != null }.usage)
        // Starting a thread with write access makes Codex trust the project and run programs its files name.
        assertEquals("read-only", script.sent("thread/start").getString("sandbox"))
        assertEquals("untrusted", script.sent("turn/start").getString("approvalPolicy"))
    }

    @Test fun codexActsOnlyAfterPermission() {
        val change = """{"method":"item/started","params":{"threadId":"t1","item":{"id":"f","type":"fileChange","changes":[{"path":"a.txt","kind":{"type":"add"},"diff":"one\ntwo\n"}]}}}"""
        val approval = """{"id":0,"method":"item/fileChange/requestApproval","params":{"threadId":"t1","turnId":"u1","itemId":"f"}}"""
        for ((answer, decision) in listOf("Allow once" to "accept", "Deny" to "decline", null to "decline")) {
            var question = ""
            codex(change, approval, question = { question = it.text; answer }).generate(request(Account.CODEX_AGENT), Cancellation()) {}
            assertTrue(question, question.contains("a.txt") && question.contains("Added 1: one\nAdded 2: two"))
            assertEquals(decision, script.received.single { it.has("result") }.getJSONObject("result").getString("decision"))
        }
    }

    @Test fun codexNeedsASignIn() {
        assertTrue(assertThrows(IllegalStateException::class.java) { codex(account = "null").generate(request(Account.CODEX_AGENT), Cancellation()) {} }.message!!.contains("Sign in"))
    }

    @Test fun codexListsVisibleModels() = assertEquals(listOf("gpt"), codex().models(Account(provider = Account.CODEX_AGENT), Cancellation()))
}
