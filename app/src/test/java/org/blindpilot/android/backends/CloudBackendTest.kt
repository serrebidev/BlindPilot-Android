package org.blindpilot.android.backends

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.blindpilot.android.core.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CloudBackendTest {
    private lateinit var server: MockWebServer
    private val backend = CloudBackend(retryDelayMs = 0)
    @Before fun start() { server = MockWebServer(); server.start() }
    @After fun stop() { server.shutdown() }
    private fun account(mode: String = "chat_completions", provider: String = "openai_compatible") =
        Account(provider = provider, baseUrl = server.url("/v1").toString(), apiKey = "secret", apiMode = mode, model = "test")
    private fun request(account: Account = account(), profile: Profile = Profile()) =
        ChatRequest(account, profile, listOf(ChatMessage("user", "Hello")))
    private fun sse(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
    private fun event(json: String) = "data: $json\n\n"

    @Test fun chatStreamPreservesReasoningAndSettings() {
        server.enqueue(sse(": ping\n\n" + event("""{"choices":[{"delta":{"reasoning_content":"Think","content":"Hi"}}]}""") + event("""{"choices":[{"delta":{"content":"!"},"finish_reason":"stop"}]}""") + event("[DONE]")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Hi!", backend.generate(request(), Cancellation(), events::add))
        assertEquals("Think", events.joinToString("") { it.reasoning })
        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer secret", recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals(2048, body.getInt("max_tokens"))
        assertEquals("system", body.getJSONArray("messages").getJSONObject(0).getString("role"))
    }

    @Test fun chatToolCallsEmitToolEvents() {
        server.enqueue(sse(event("""{"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"get_weather","arguments":"{}"}}]}}]}""") +
            event("""{"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"get_weather","arguments":"{}"}}]}}]}""") +
            event("""{"choices":[{"delta":{"content":"Sunny"},"finish_reason":"stop"}]}""") + event("[DONE]")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Sunny", backend.generate(request(), Cancellation(), events::add))
        val tools = events.filter { it.kind == GenerationEventKind.TOOL }
        assertEquals("A repeated tool call is one activity", 1, tools.size)
        assertEquals("get_weather", tools.single().toolName)
        assertEquals("Remote tool requested: get_weather", tools.single().status)
        assertEquals(tools.single().status, tools.single().toolSummary)
        assertFalse(tools.single().toolDone)
        assertTrue(events.filter { it.text.isNotEmpty() }.all { it.kind == GenerationEventKind.STATUS })
    }

    @Test fun chatStreamFinalChunkUsageIsReportedOnce() {
        server.enqueue(sse(event("""{"choices":[{"delta":{"content":"Hi"}}]}""") +
            event("""{"choices":[],"usage":{"prompt_tokens":12300,"completion_tokens":4500,"total_tokens":16800,"cost":0.42}}""") + event("[DONE]")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Hi", backend.generate(request(), Cancellation(), events::add))
        val reported = events.mapNotNull { it.usage }
        assertEquals("Usage is emitted once per turn", 1, reported.size)
        assertEquals(TurnUsage(12300, 4500, 16800, 0.42), reported.single())
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue("Streaming asks for the usage chunk", body.getJSONObject("stream_options").getBoolean("include_usage"))
    }

    @Test fun chatNonStreamingUsageIsReported() {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Done"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Done", backend.generate(request(profile = Profile(streaming = false)), Cancellation(), events::add))
        assertEquals(TurnUsage(10, 5, 15, null), events.mapNotNull { it.usage }.single())
    }

    @Test fun absentUsageStaysUnknown() {
        server.enqueue(sse(event("""{"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}""") + event("[DONE]")))
        val events = mutableListOf<GenerationEvent>()
        backend.generate(request(), Cancellation(), events::add)
        assertTrue("No usage object means no usage event, not zeroes", events.none { it.usage != null })
    }

    @Test fun responsesUsageIsReportedFromCompletedEventAndBody() {
        server.enqueue(sse(event("""{"type":"response.output_text.delta","delta":"Answer"}""") +
            event("""{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":100,"output_tokens":40,"total_tokens":140}}}""")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Answer", backend.generate(request(account("responses")), Cancellation(), events::add))
        assertEquals(TurnUsage(100, 40, 140, null), events.mapNotNull { it.usage }.single())
        server.enqueue(MockResponse().setBody("""{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Again"}]}],"usage":{"input_tokens":7,"output_tokens":3,"total_tokens":10}}"""))
        val plain = mutableListOf<GenerationEvent>()
        assertEquals("Again", backend.generate(request(account("responses"), Profile(streaming = false)), Cancellation(), plain::add))
        assertEquals(TurnUsage(7, 3, 10, null), plain.mapNotNull { it.usage }.single())
    }

    @Test fun messagesUsageMergesStartAndDeltaCounts() {
        server.enqueue(sse(event("""{"type":"message_start","message":{"usage":{"input_tokens":100,"output_tokens":1}}}""") +
            event("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude"}}""") +
            event("""{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":42}}""") +
            event("""{"type":"message_stop"}""")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Claude", backend.generate(request(account("messages")), Cancellation(), events::add))
        assertEquals("The delta count is cumulative, not added to the start count",
            TurnUsage(100, 42, 142, null), events.mapNotNull { it.usage }.single())
        server.enqueue(MockResponse().setBody("""{"content":[{"type":"text","text":"Plain"}],"usage":{"input_tokens":9,"output_tokens":4}}"""))
        val plain = mutableListOf<GenerationEvent>()
        assertEquals("Plain", backend.generate(request(account("messages"), Profile(streaming = false)), Cancellation(), plain::add))
        assertEquals(TurnUsage(9, 4, 13, null), plain.mapNotNull { it.usage }.single())
    }

    @Test fun responsesToolItemsEmitToolEvents() {
        server.enqueue(sse(event("""{"type":"response.output_item.added","item":{"type":"web_search_call"}}""") +
            event("""{"type":"response.output_text.delta","delta":"Found"}""") +
            event("""{"type":"response.completed","response":{"status":"completed"}}""")))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Found", backend.generate(request(account("responses")), Cancellation(), events::add))
        val tools = events.filter { it.kind == GenerationEventKind.TOOL }
        assertEquals(1, tools.size)
        assertEquals("web_search_call", tools.single().toolName)
        assertEquals("Remote tool: web_search_call", tools.single().status)
    }

    @Test fun responsesStreamRequiresCompletion() {
        server.enqueue(sse(event("""{"type":"response.output_text.delta","delta":"Answer"}""") + event("""{"type":"response.completed","response":{"status":"completed"}}""")))
        assertEquals("Answer", backend.generate(request(account("responses")), Cancellation()) {})
        assertEquals("/v1/responses", server.takeRequest().path)
        server.enqueue(sse(event("""{"type":"response.output_text.delta","delta":"Partial"}""")))
        val failure = assertThrows(IOException::class.java) { backend.generate(request(account("responses")), Cancellation()) {} }
        assertTrue(failure.message!!.contains("before"))
    }

    @Test fun messagesStreamAndSystemShape() {
        server.enqueue(sse(event("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude"}}""") + event("""{"type":"message_stop"}""")))
        assertEquals("Claude", backend.generate(request(account("messages")), Cancellation()) {})
        val recorded = server.takeRequest()
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        val body = JSONObject(recorded.body.readUtf8())
        assertTrue(body.getString("system").contains("blind"))
        assertEquals(1, body.getJSONArray("messages").length())
    }

    @Test fun structuredErrorsInHttpAndStreamAreReported() {
        // 429 is transient: the first try and both retries fail, then the error is reported.
        repeat(3) { server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota exceeded"}}""")) }
        val http = assertThrows(IOException::class.java) { backend.generate(request(), Cancellation()) {} }
        assertTrue(http.message!!.contains("429")); assertTrue(http.message!!.contains("Quota exceeded"))
        assertEquals(3, server.requestCount)
        server.enqueue(sse(event("""{"type":"error","error":{"message":"Overloaded"}}""")))
        assertTrue(assertThrows(IOException::class.java) { backend.generate(request(account("messages")), Cancellation()) {} }.message!!.contains("Overloaded"))
        assertEquals("An error inside a stream is not retried", 4, server.requestCount)
    }

    @Test fun transientFailureIsRetriedOnlyBeforeOutput() {
        // No Retry-After: OkHttp itself replays a 503 that says Retry-After: 0.
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Back"},"finish_reason":"stop"}]}"""))
        val events = mutableListOf<GenerationEvent>()
        assertEquals("Back", backend.generate(request(profile = Profile(streaming = false)), Cancellation(), events::add))
        assertTrue(events.first().status.contains("retry 1 of 2"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Bad model"}}"""))
        assertThrows(IOException::class.java) { backend.generate(request(), Cancellation()) {} }
        assertEquals("A 400 is not retried", 3, server.requestCount)
        // Text arrived, then the stream broke off: no replay, the partial answer stands.
        server.enqueue(sse(event("""{"choices":[{"delta":{"content":"Part"}}]}""")))
        assertThrows(IOException::class.java) { backend.generate(request(), Cancellation()) {} }
        assertEquals(4, server.requestCount)
        assertEquals(30_000L, CloudBackend.retryAfterMs("30"))
        assertNull(CloudBackend.retryAfterMs("soon"))
    }

    @Test fun cancellationClosesBlockedNetworkRead() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {}\n\n").setBodyDelay(4, TimeUnit.SECONDS))
        val cancellation = Cancellation()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = executor.submit<Boolean> { try { backend.generate(request(), cancellation) {}; false } catch (_: IOException) { true } }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            cancellation.cancel()
            // The body is delayed longer than this wait; only cancellation can end the read in time.
            assertTrue(task.get(2, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }

    @Test fun modelListIsDistinctSortedAndAuthenticated() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"z"},{"id":"A"},{"id":"z"}]}"""))
        assertEquals(listOf("A", "z"), backend.models(account(), Cancellation()))
        assertEquals("/v1/models", server.takeRequest().path)
    }

    @Test fun ollamaModelsWorkWithNoApiKeyAndNoAuthHeader() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"llama3.2"},{"id":"qwen3"}]}"""))
        val ollama = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), apiKey = "", model = "llama3.2")
        assertEquals(listOf("llama3.2", "qwen3"), backend.models(ollama, Cancellation()))
        val recorded = server.takeRequest()
        assertEquals("/v1/models", recorded.path)
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test fun textAttachmentIsInlinedAndUnsupportedImagesFailBeforeSend() {
        val file = File.createTempFile("blindpilot", ".txt").apply { writeText("Attached text") }
        try {
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"},"finish_reason":"stop"}]}"""))
            val req = request(profile = Profile(streaming = false)).copy(messages = listOf(ChatMessage("user", "Read", listOf(Attachment("note.txt", "text/plain", file.path)))))
            assertEquals("OK", backend.generate(req, Cancellation()) {})
            assertTrue(server.takeRequest().body.readUtf8().contains("Attached text"))
            assertThrows(IllegalArgumentException::class.java) { backend.generate(req.copy(messages = listOf(ChatMessage("user", "", listOf(Attachment("photo.png", "image/png", file.path))))), Cancellation()) {} }
            assertEquals(1, server.requestCount)
        } finally { file.delete() }
    }

    @Test fun nonStreamingResponsesAndMessagesAreDecoded() {
        server.enqueue(MockResponse().setBody("""{"output":[{"type":"message","content":[{"type":"output_text","text":"Responses"}]}]}"""))
        assertEquals("Responses", backend.generate(request(account("responses"), Profile(streaming = false)), Cancellation()) {})
        server.enqueue(MockResponse().setBody("""{"content":[{"type":"text","text":"Messages"}]}"""))
        assertEquals("Messages", backend.generate(request(account("messages"), Profile(streaming = false)), Cancellation()) {})
    }
}
