package org.blindpilot.android.remote

import org.json.JSONArray
import org.json.JSONObject

/**
 * One conversation on another computer, as watch replies build it here.
 *
 * This mirrors the desktop controller's merge rules (remote_protocol on
 * desktop): reply messages are the next slice after what the host was told
 * we have (or all of them again when it shrank, with messageCount as the
 * host's total); a streaming response arrives whole or as a byte-counted
 * tail whose offset is in UTF-8 bytes; a prompt is present on every reply
 * while one waits and absent once answered. [fromJson] is what the next
 * watch sends back.
 */
class RemoteConversation(val conversationId: String) {
    var title: String = ""
    var folder: String = ""
    var model: String = ""
    var provider: String = ""
    var providerKind: String = ""
    var statusBar: List<String> = emptyList()
    var turn: Int = 0
    var generation: Int = 0
    var outcome: String = ""
    var error: String = ""
    var messages: List<RemoteMessage> = emptyList()
    var streamText: String = ""
    var streamReasoning: String = ""
    var running: Boolean = false
    var status: String = ""
    var runningTool: String = ""

    /** The waiting question/permission prompt payload, when one waits. */
    var prompt: JSONObject? = null
    var promptRound: Int = 0
    var details: JSONObject? = null

    private var rev: String = ""
    private var streamOffset: Int = 0

    data class RemoteMessage(
        val id: Int,
        val role: String,
        val content: String,
        val reasoning: String = "",
        val name: String = "",
        val state: String = "",
        val cut: Boolean = false,
    )

    /** What the next watch sends: everything this view already has. */
    fun fromJson(): JSONObject = JSONObject()
        .put("rev", rev)
        .put("messages", messages.size)
        .put("stream", streamOffset)
        .put("promptRound", promptRound)

    fun applyWatch(reply: JSONObject) {
        val changed = reply.optString("rev") != rev
        if (changed) {
            if (reply.has("title")) title = reply.optString("title")
            if (reply.has("folder")) folder = reply.optString("folder")
            if (reply.has("model")) model = reply.optString("model")
            if (reply.has("provider")) provider = reply.optString("provider")
            if (reply.has("providerKind")) providerKind = reply.optString("providerKind")
            if (reply.has("statusBar")) {
                val bar = reply.optJSONArray("statusBar")
                statusBar = if (bar != null) List(bar.length()) { bar.optString(it) } else emptyList()
            }
            if (reply.has("turn")) turn = reply.optInt("turn")
            if (reply.has("generation")) generation = reply.optInt("generation")
            if (reply.has("outcome")) outcome = reply.optString("outcome")
            if (reply.has("error")) error = reply.optString("error")
            if (!reply.has("prompt")) prompt = null
            if (!reply.has("details")) details = null
        }
        applyMessages(reply)
        applyStream(reply)
        if (reply.has("running")) running = reply.optBoolean("running")
        if (reply.has("status")) status = reply.optString("status")
        if (reply.has("runningTool")) runningTool = reply.optString("runningTool")
        reply.optJSONObject("prompt")?.let { waiting ->
            prompt = waiting
            if (reply.has("promptRound")) promptRound = reply.optInt("promptRound")
        }
        reply.optJSONObject("details")?.let { details = it }
        if (reply.optString("rev").isNotEmpty()) rev = reply.optString("rev")
    }

    private fun applyMessages(reply: JSONObject) {
        val incoming = reply.optJSONArray("messages") ?: return
        val fresh = List(incoming.length()) { index -> messageFrom(incoming.optJSONObject(index)) }
        val count = if (reply.has("messageCount")) reply.optInt("messageCount") else messages.size + fresh.size
        messages = when {
            count < messages.size || count <= fresh.size -> fresh
            else -> messages.take(count - fresh.size) + fresh
        }
        if (fresh.isNotEmpty()) {
            streamText = ""
            streamReasoning = ""
            streamOffset = 0
        }
    }

    private fun applyStream(reply: JSONObject) {
        if (!reply.has("text")) return
        val text = reply.optString("text")
        if (reply.has("stream")) {
            val offset = reply.optInt("stream")
            streamText = sliceBytes(streamText, offset) + text
            streamOffset = offset
            return
        }
        streamText = text
        if (reply.has("reasoning")) streamReasoning = reply.optString("reasoning")
        streamOffset = streamText.toByteArray(Charsets.UTF_8).size
    }

    companion object {
        /** The first [count] UTF-8 bytes of [text], whole characters only. */
        fun sliceBytes(text: String, count: Int): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (count >= bytes.size) return text
            return String(bytes, 0, maxOf(0, count), Charsets.UTF_8)
        }

        fun messageFrom(entry: JSONObject?): RemoteMessage = RemoteMessage(
            id = entry?.optInt("id") ?: 0,
            role = entry?.optString("role").orEmpty(),
            content = entry?.optString("content").orEmpty(),
            reasoning = entry?.optString("reasoning").orEmpty(),
            name = entry?.optString("name").orEmpty(),
            state = entry?.optString("state").orEmpty(),
            cut = entry?.optBoolean("cut", false) ?: false,
        )

        /** Conversations of a list reply (id/title/folder/running). */
        fun parseConversations(reply: JSONObject?): List<JSONObject> {
            val entries = reply?.optJSONArray("conversations") ?: return emptyList()
            return List(entries.length()) { entries.optJSONObject(it) }
                .filter { !it.optString("id").isEmpty() }
        }

        /** Devices of a devices reply, as plain maps for the UI. */
        fun parseDevices(data: JSONObject?): List<Map<String, Any>> {
            val entries = data?.optJSONArray("devices") ?: return emptyList()
            return List(entries.length()) { entries.optJSONObject(it) }
                .filter { !it.optString("device_id").isEmpty() }
                .map { entry ->
                    mapOf(
                        "id" to entry.optString("device_id"),
                        "name" to entry.optString("name").ifEmpty { entry.optString("device_id") },
                        "platform" to entry.optString("platform"),
                        "online" to entry.optBoolean("online"),
                        "this_device" to entry.optBoolean("this_device"),
                        "shared" to entry.optBoolean("shared"),
                        "owner" to entry.optString("owner"),
                        "access" to entry.optString("access"),
                    )
                }
        }
    }
}
