package org.blindpilot.android.agent

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.blindpilot.android.core.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Replies copied in shape from a live OpenCode 2.6.7 server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OpenCodeBackendTest {
    private lateinit var server: MockWebServer
    private val calls = CopyOnWriteArrayList<Pair<String, String>>()
    private var streams = mutableListOf<MockResponse>()
    private val answers = mutableMapOf<String, String>()
    @Volatile private var dropped = ""

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                if (path == "/api/event") return synchronized(streams) { streams.removeAt(0) }
                val key = "${request.method} $path"
                calls += key to request.body.readUtf8()
                if (key == dropped) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                return MockResponse().setBody(answers[key] ?: when (key) {
                    "POST /api/session" -> """{"data":{"id":"ses_1"}}"""
                    "POST /api/session/ses_1/prompt" -> """{"data":{"id":"msg_1"}}"""
                    else -> if (request.method == "GET") """{"data":[]}""" else ""
                })
            }
        }
        server.start()
    }
    @After fun stop() = server.shutdown()

    private fun account(session: String = "") = Account(provider = Account.REMOTE_AGENT, baseUrl = server.url("/").toString(), username = "opencode", apiKey = "secret", sessionId = session)
    private fun event(type: String, data: String) = """data: {"id":"evt","type":"$type","data":$data}""" + "\n\n"
    private val connected = event("server.connected", "{}")
    private fun stream(vararg events: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(connected + events.joinToString(""))
    private fun ask(text: String = "Hi", account: Account = account(), backend: OpenCodeBackend = OpenCodeBackend(reconnectDelayMs = 0), earlier: List<ChatMessage> = emptyList(), events: MutableList<GenerationEvent> = mutableListOf()) =
        backend.generate(ChatRequest(account, Profile(systemPrompt = "Be brief."), earlier + ChatMessage("user", text)), Cancellation()) { events += it }
    private fun body(key: String) = calls.single { it.first == key }.second
    private val done = event("session.execution.succeeded", """{"sessionID":"ses_1"}""")

    @Test fun streamsOneTurnAndAsksBeforeChangesByDefault() {
        streams += stream(event("session.text.delta", """{"sessionID":"other","delta":"not mine"}"""),
            event("session.reasoning.delta", """{"sessionID":"ses_1","delta":"Hmm"}"""),
            event("session.tool.input.started", """{"sessionID":"ses_1","id":"c1","name":"shell"}"""),
            event("session.tool.called", """{"sessionID":"ses_1","id":"c1","input":{"command":"ls"}}"""),
            event("session.tool.success", """{"sessionID":"ses_1","id":"c1","content":[{"type":"text","text":"a.py"}]}"""),
            event("session.text.started", """{"sessionID":"ses_1"}"""), event("session.text.delta", """{"sessionID":"ses_1","delta":"One "}"""), event("session.text.delta", """{"sessionID":"ses_1","delta":"file"}"""),
            event("session.step.ended", """{"sessionID":"ses_1","tokens":{"input":10,"output":2},"cost":0.5}"""), done)
        val events = mutableListOf<GenerationEvent>()
        var session = ""
        assertEquals("One file", ask(backend = OpenCodeBackend(onSession = { session = it }), events = events))
        assertEquals("ses_1", session)
        assertEquals(listOf("shell", "edit", "external_directory"), JSONObject(body("POST /api/session")).getJSONArray("permissions").let { a -> List(a.length()) { a.getJSONObject(it).also { r -> assertEquals("ask", r.getString("effect")) }.getString("action") } })
        assertEquals("Hmm", events.joinToString("") { it.reasoning })
        assertEquals("ls\na.py", events.last { it.toolDone }.toolSummary)
        assertEquals(TurnUsage(10, 2, 12, 0.5), events.last { it.usage != null }.usage)
        assertTrue(body("PUT /api/experimental/session/ses_1/instructions/entries/blindpilot").contains("Be brief."))
    }

    private val permission = event("permission.asked", """{"id":"per_1","sessionID":"ses_1","action":"edit","resources":["a.py"],"save":["a.py"],"metadata":{"files":[{"file":"a.py","status":"modified","additions":1,"deletions":1,"patch":"@@ -1,2 +1,2 @@\n keep\n-old\n+new\n"}]}}""")

    @Test fun permissionShowsTheChangeInWordsAndSendsTheChoice() {
        streams += stream(permission, done)
        var question: AgentQuestion? = null
        ask(backend = OpenCodeBackend(onQuestion = { question = it; "Allow once" }))
        assertTrue(question!!.text, question!!.text.contains("Removed 2: old\nAdded 2: new"))
        assertEquals("once", JSONObject(body("POST /api/session/ses_1/permission/per_1/reply")).getString("decision"))
    }

    @Test fun noAnswerRefusesAndEndsWithoutAnError() {
        streams += stream(permission, event("session.execution.interrupted", """{"sessionID":"ses_1"}"""))
        assertTrue(ask().contains("you did not allow"))
        assertEquals("reject", JSONObject(body("POST /api/session/ses_1/permission/per_1/reply")).getString("decision"))
    }

    @Test fun aFailingQuestionStillRefuses() {
        streams += stream(permission)
        assertThrows(IllegalStateException::class.java) { ask(backend = OpenCodeBackend(onQuestion = { error("Question timed out") })) }
        assertEquals("reject", JSONObject(body("POST /api/session/ses_1/permission/per_1/reply")).getString("decision"))
    }

    @Test fun formAnswersUseOptionValues() {
        val form = """{"form":{"id":"f1","sessionID":"ses_1","title":"Questions","fields":[{"key":"q0","type":"string","title":"Colour?","options":[{"value":"r","label":"Red"}],"custom":true},{"key":"q1","type":"multiselect","options":[{"value":"a","label":"A"},{"value":"b","label":"B","description":"second"}]}]}}"""
        streams += stream(event("form.created", form), done)
        ask(backend = OpenCodeBackend(onQuestion = { if (it.multiSelect) """["B: second"]""" else "Red" }))
        assertEquals("""{"q0":"r","q1":["b"]}""", JSONObject(body("POST /api/session/ses_1/form/f1/reply")).getJSONObject("answer").toString())
    }

    @Test fun aLostStreamIsReadAgainAndThePromptIsSentOnce() {
        streams += stream(event("session.text.delta", """{"sessionID":"ses_1","delta":"Half"}"""))
        streams += stream()
        answers["GET /api/session/active"] = """{"data":{}}"""
        answers["GET /api/session/ses_1/message"] = """{"data":[{"id":"i","type":"idle","outcome":"succeeded"},{"id":"a","type":"assistant","content":[{"type":"text","text":"Half and whole"}]},{"id":"msg_1","type":"user","text":"Hi"},{"id":"z","type":"assistant","content":[{"type":"text","text":"older"}]}]}"""
        assertEquals("Half and whole", ask())
        assertEquals(1, calls.count { it.first.endsWith("/prompt") })
    }

    @Test fun aPromptWhoseReplyIsLostIsNotSentAgain() {
        streams += stream(); streams += stream()
        dropped = "POST /api/session/ses_1/prompt"
        assertTrue(assertThrows(IllegalStateException::class.java) { ask() }.message!!.contains("Check the session"))
        assertEquals(1, calls.count { it.first == dropped })
    }

    @Test fun aFailedTurnReportsTheServersMessage() {
        streams += stream(event("session.execution.failed", """{"sessionID":"ses_1","error":{"message":"Model unavailable: x/y"}}"""))
        assertEquals("Model unavailable: x/y", assertThrows(IllegalStateException::class.java) { ask() }.message)
    }

    @Test fun aNewSessionGetsTheEarlierConversationAndAnOldOneDoesNot() {
        streams += stream(done); streams += stream(done)
        val earlier = listOf(ChatMessage("user", "First"), ChatMessage("assistant", "Reply"))
        ask("Next", earlier = earlier)
        assertTrue(JSONObject(body("POST /api/session/ses_1/prompt")).getString("text").let { "assistant: Reply" in it && it.endsWith("Next") })
        calls.clear()
        ask("Next", account("ses_1"), earlier = earlier)
        assertEquals("Next", JSONObject(body("POST /api/session/ses_1/prompt")).getString("text"))
        assertTrue(calls.none { it.first == "POST /api/session" })
    }

    @Test fun knownSlashCommandsRunAsCommands() {
        streams += stream(done)
        answers["GET /api/command"] = """{"data":[{"name":"review"}]}"""
        ask("/review the diff")
        assertEquals("the diff", JSONObject(body("POST /api/session/ses_1/command")).getString("text"))
    }

    @Test fun anotherWebServerIsNamedClearly() {
        answers["GET /api/model"] = "<!doctype html>"
        assertTrue(assertThrows(IllegalStateException::class.java) { OpenCodeBackend().models(account(), Cancellation()) }.message!!.contains("OpenCode 2"))
    }

    @Test fun historyJoinsStepsOfOneReply() {
        answers["GET /api/session/ses_1/message"] = """{"data":[{"type":"idle"},{"type":"assistant","content":[{"type":"text","text":"Two"}]},{"type":"assistant","content":[{"type":"tool","name":"shell"},{"type":"text","text":"One"}]},{"type":"user","text":"Go"}]}"""
        assertEquals(listOf(ChatMessage("user", "Go"), ChatMessage("assistant", "One\n\nTwo")), OpenCodeBackend().history(account(), "ses_1", Cancellation()))
    }

    @Test fun plainHttpNeedsAPrivateAddressAndConsent() {
        assertEquals("192.168.1.10", OpenCodeBackend.endpoint("192.168.1.10:4096", true).host)
        assertTrue(OpenCodeBackend.endpoint("https://example.com", false).isHttps)
        assertThrows(IllegalArgumentException::class.java) { OpenCodeBackend.endpoint("http://192.168.1.10:4096", false) }
        for (host in listOf("http://example.com", "http://8.8.8.8", "http://100.128.0.1", "http://172.32.0.1", "http://10.0.0.1.example.com", "http://[2001:db8::1]"))
            assertThrows(host, IllegalArgumentException::class.java) { OpenCodeBackend.endpoint(host, true) }
        for (host in listOf("pc", "pc.local", "pc.tail1.ts.net", "100.64.0.1", "10.0.0.1", "172.16.0.1")) assertTrue(host, OpenCodeBackend.isPrivateHost(host))
    }

    private fun follow(answer: String?): String {
        streams += stream(permission, event("session.text.delta", """{"sessionID":"ses_1","delta":"Done"}"""), done)
        answers["GET /api/session/active"] = """{"data":{"ses_1":{}}}"""
        return OpenCodeBackend(onQuestion = { answer }, reconnectDelayMs = 0).generate(ChatRequest(account("ses_1"), Profile(), emptyList(), follow = true), Cancellation()) {}
    }

    @Test fun followingSendsNothingAndLeavesAnUnansweredQuestionOpen() {
        assertEquals("Done", follow(null))
        assertTrue(calls.toString(), calls.none { it.first.startsWith("POST") })
    }

    @Test fun aQuestionCanBeAnsweredWhileFollowing() {
        follow("Allow once")
        assertEquals("once", JSONObject(body("POST /api/session/ses_1/permission/per_1/reply")).getString("decision"))
    }

    @Test fun browserSignInAsksItsFormAndSendsThePastedAddress() {
        answers["GET /api/integration"] = """{"data":[{"id":"p","name":"P","methods":[{"id":"m","type":"oauth","label":"Browser","form":[{"key":"kind","type":"string","title":"Kind?","options":[{"value":"x","label":"X"}]}]}]},{"id":"none","name":"None","methods":[{"type":"env"}]}]}"""
        answers["POST /api/integration/p/connect/oauth"] = """{"data":{"attemptID":"con_1","url":"https://example.com/a","instructions":"Go","mode":"auto","paste":true}}"""
        answers["GET /api/integration/p/connect/oauth/con_1"] = """{"data":{"status":"complete"}}"""
        val backend = OpenCodeBackend(onQuestion = { if (it.choices.isEmpty()) " http://127.0.0.1:1/cb?code=1 " else "X" })
        val provider = backend.providers(account(), Cancellation()).single()
        assertFalse(provider.takesKey)
        var shown = ""
        backend.signIn(account(), "p", provider.signIns.single(), Cancellation()) { url, _ -> shown = url }
        assertEquals("https://example.com/a", shown)
        assertEquals("x", JSONObject(body("POST /api/integration/p/connect/oauth")).getJSONObject("answer").getString("kind"))
        assertEquals("http://127.0.0.1:1/cb?code=1", JSONObject(body("POST /api/integration/p/connect/oauth/con_1/complete")).getString("code"))
        assertTrue(calls.none { it.first.startsWith("DELETE") })
    }

    @Test fun aFailedBrowserSignInIsReportedAndRemoved() {
        answers["POST /api/integration/p/connect/oauth"] = """{"data":{"attemptID":"con_1","url":"https://example.com/a","mode":"auto"}}"""
        answers["GET /api/integration/p/connect/oauth/con_1"] = """{"data":{"status":"failed","message":"Denied"}}"""
        assertEquals("Denied", assertThrows(IllegalStateException::class.java) { OpenCodeBackend().signIn(account(), "p", AgentSignIn("m", "Browser", null), Cancellation()) { _, _ -> } }.message)
        assertEquals("DELETE /api/integration/p/connect/oauth/con_1", calls.last().first)
    }
}
