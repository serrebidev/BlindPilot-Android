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
