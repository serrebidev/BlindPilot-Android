package org.blindpilot.android.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RemoteConversationTest {
    private fun msg(id: Int, role: String = "assistant", content: String = "hi") =
        JSONObject().put("id", id).put("role", role).put("content", content).put("reasoning", "").put("cut", false)

    private fun reply(rev: String, messages: List<JSONObject> = emptyList(), count: Int? = null, vararg extra: Pair<String, Any>): JSONObject {
        val array = org.json.JSONArray()
        messages.forEach { array.put(it) }
        val out = JSONObject().put("protocol", 1).put("rev", rev).put("messages", array)
        if (count != null) out.put("messageCount", count)
        for ((key, value) in extra) out.put(key, value)
        return out
    }

    @Test fun firstWatchFillsTheModel() {
        val remote = RemoteConversation("c1")
        remote.applyWatch(reply("r1", listOf(msg(1, "user", "hello"), msg(2, content = "answer")), count = 2, "title" to "T"))
        assertEquals("T", remote.title)
        assertEquals(listOf("hello", "answer"), remote.messages.map { it.content })
        assertEquals(2, remote.fromJson().optInt("messages"))
        assertEquals("r1", remote.fromJson().optString("rev"))
    }

    @Test fun appendedMessagesStitchWithoutDuplication() {
        val remote = RemoteConversation("c1")
        remote.applyWatch(reply("r1", listOf(msg(1, "user", "one")), count = 1))
        remote.applyWatch(reply("r2", listOf(msg(2, content = "two")), count = 2))
        assertEquals(listOf("one", "two"), remote.messages.map { it.content })
    }

    @Test fun shrunkConversationReplacesTheModel() {
        val remote = RemoteConversation("c1")
        remote.applyWatch(reply("r1", listOf(msg(1), msg(2), msg(3)), count = 3))
        remote.applyWatch(reply("r2", listOf(msg(1, content = "only")), count = 1))
        assertEquals(listOf("only"), remote.messages.map { it.content })
    }

    @Test fun streamTailAdvancesByBytes() {
        val remote = RemoteConversation("c1")
        val text = "é".repeat(100)
        remote.applyWatch(JSONObject().put("rev", "r1").put("text", text.take(40)).put("stream", 80))
        assertEquals("é".repeat(40), remote.streamText)
        assertEquals(80, remote.fromJson().optInt("stream"))
        remote.applyWatch(JSONObject().put("rev", "r1").put("text", text.drop(40)).put("stream", 120))
        assertEquals(text.drop(40), remote.streamText.drop(40))
        assertEquals(120, remote.fromJson().optInt("stream"))
    }

    @Test fun promptClearsWhenAnswered() {
        val remote = RemoteConversation("c1")
        val prompt = JSONObject().put("kind", "question")
        remote.applyWatch(JSONObject().put("rev", "r1").put("prompt", prompt).put("promptRound", 1))
        assertEquals(prompt.toString(), remote.prompt.toString())
        assertEquals(1, remote.promptRound)
        remote.applyWatch(JSONObject().put("rev", "r2"))
        assertNull(remote.prompt)
    }

    @Test fun applyWatchToleratesJunk() {
        val remote = RemoteConversation("c1")
        remote.applyWatch(JSONObject())
        remote.applyWatch(JSONObject().put("messages", "nope"))
        assertTrue(remote.messages.isEmpty())
    }

    @Test fun parseHelpers() {
        val conversations = RemoteConversation.parseConversations(
            JSONObject("""{"conversations":[{"id":"c1","title":"T","running":true},{"id":""}]}""")
        )
        assertEquals(1, conversations.size)
        assertTrue(conversations[0].optBoolean("running"))
        val devices = RemoteConversation.parseDevices(
            JSONObject("""{"devices":[{"device_id":"d","name":"PC","online":true},{"name":"no id"}]}""")
        )
        assertEquals(1, devices.size)
        assertEquals("PC", devices[0]["name"])
        assertEquals(true, devices[0]["online"])
    }
}
