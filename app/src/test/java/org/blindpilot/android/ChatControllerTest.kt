package org.blindpilot.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.blindpilot.android.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatControllerTest {
    private lateinit var server: MockWebServer
    @Before fun start() { server = MockWebServer(); server.start() }
    @After fun stop() { server.shutdown() }

    private fun reply() = MockResponse().setHeader("Content-Type", "text/event-stream").setBodyDelay(1, TimeUnit.SECONDS).setBody(
        "data: {\"choices\":[{\"delta\":{\"reasoning\":\"Pondering\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"Answer\"}}]}\n\n" +
            "data: [DONE]\n\n")

    private fun waitUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!done() && System.currentTimeMillis() < deadline) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(50) }
        assertTrue(done())
    }

    @Test fun queuedMessageIsSentAfterTheAnswer() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val store = controller.store
        val cloud = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), model = "test")
        val id = store.newConversation("Queue", cloud.id, "")
        server.enqueue(reply()); server.enqueue(reply())
        controller.send(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "One"))), deviceActions = false)
        controller.queue(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "Two"))), interrupt = false)
        assertEquals("queued", store.rows(id).last().state)
        waitUntil { !controller.busy && store.rows(id).size == 4 && store.rows(id).all { it.state == "complete" } }
        assertEquals(listOf("One", "Answer", "Two", "Answer"), store.messages(id).map { it.content }.let { listOf(it[0], it[1], it[2], it[3]) })
        server.takeRequest()
        assertTrue("The second request carries the first answer", server.takeRequest().body.readUtf8().contains("Answer"))
    }

    @Test fun stopHandsQueuedMessagesBack() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val store = controller.store
        val cloud = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), model = "test")
        val id = store.newConversation("Queue stop", cloud.id, "")
        server.enqueue(reply())
        controller.send(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "One"))), deviceActions = false)
        controller.queue(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "Two"))), interrupt = false)
        controller.stop(id)
        waitUntil { !controller.busy && store.rows(id).last().state == "unsent" }
        assertEquals(1, server.requestCount.coerceAtLeast(1))
    }

    @Test fun agentSessionBelongsToOneAccount() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val agent = Account(provider = Account.REMOTE_AGENT)
        controller.setAgentSession("chat", agent, "ses_1")
        assertEquals("ses_1", controller.agentSession("chat", agent))
        assertEquals("", controller.agentSession("chat", agent.copy(id = "other")))
        controller.setAgentSession("chat", null, "")
        assertEquals("", controller.agentSession("chat", agent))
    }

    @Test fun toolEventsBecomeTransientActivityRows() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val store = controller.store
        val cloud = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), model = "test")
        val id = store.newConversation("Tools", cloud.id, "")
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"type\":\"function\",\"function\":{\"name\":\"get_weather\"}}]}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"Answer\"}}]}\n\n" +
                "data: [DONE]\n\n"))
        controller.send(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "Weather?"))), deviceActions = false)
        val deadline = System.currentTimeMillis() + 15_000
        while (controller.busy && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(controller.busy)
        val (responseId, rows) = controller.activities(id)!!
        assertEquals("Activity belongs to the response it served", store.rows(id).last().id, responseId)
        assertEquals(1, rows.size)
        assertEquals("get_weather", rows.single().name)
        assertFalse(rows.single().subagent)
        assertEquals("A finished turn leaves no row running", ActivityState.DONE, rows.single().state)
        assertFalse("Activity rows are never saved", store.messages(id).any { it.content.contains("get_weather") })
    }

    @Test fun reportedUsageAccumulatesPerConversationInMemoryAndStore() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val store = controller.store
        val cloud = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), model = "test")
        val id = store.newConversation("Usage", cloud.id, "")
        val other = store.newConversation("No usage", cloud.id, "")
        assertNull(controller.conversationUsage(id))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            "data: {\"choices\":[{\"delta\":{\"content\":\"Answer\"}}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15,\"cost\":0.01}}\n\n" +
                "data: [DONE]\n\n"))
        controller.send(id, ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "Question"))), deviceActions = false)
        val deadline = System.currentTimeMillis() + 15_000
        while (controller.busy && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(controller.busy)
        val usage = controller.conversationUsage(id)!!
        assertEquals(ConversationUsage(10, 5, 15, 0.01, 1, 1), usage)
        assertEquals("Totals are persisted, not only in memory", usage, store.usageFor(id))
        assertNull("Another conversation is untouched", controller.conversationUsage(other))
    }

    @Test fun chatsRunSideBySideAndExclusiveWorkWaits() {
        val controller = ChatController.get(ApplicationProvider.getApplicationContext<Context>())
        val store = controller.store
        val cloud = Account(provider = "ollama", baseUrl = server.url("/v1").toString(), model = "test")
        fun request() = ChatRequest(cloud, Profile(), listOf(ChatMessage("user", "Question")))
        val first = store.newConversation("First", cloud.id, "")
        val second = store.newConversation("Second", cloud.id, "")
        server.enqueue(reply()); server.enqueue(reply())

        controller.send(first, request(), deviceActions = false)
        controller.send(second, request(), deviceActions = false)
        assertTrue(controller.running(first) && controller.running(second))
        assertThrows("One task per chat", IllegalStateException::class.java) { controller.send(first, request(), deviceActions = false, saveUser = false) }
        val local = request().copy(account = Account(provider = "local", model = "model.gguf"))
        assertThrows("The on-device model runs alone", IllegalStateException::class.java) { controller.send(store.newConversation("Local", "", ""), local, deviceActions = false) }

        val deadline = System.currentTimeMillis() + 15_000
        while (controller.busy && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(controller.busy)
        for (id in listOf(first, second)) {
            assertEquals(listOf("user/complete/Question", "assistant/complete/Answer"), store.rows(id).map { "${it.message.role}/${it.state}/${it.message.content}" })
            val (responseId, text) = controller.thinking(id)!!
            assertEquals("Thinking belongs to the response it preceded", store.rows(id).last().id, responseId)
            assertEquals("Pondering", text)
            assertFalse("Thinking is never saved", store.messages(id).any { it.content.contains("Pondering") })
        }
    }
}
