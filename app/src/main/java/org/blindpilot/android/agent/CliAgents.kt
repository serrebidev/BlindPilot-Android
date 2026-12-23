package org.blindpilot.android.agent

import org.blindpilot.android.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Starts an agent program in the account's project folder with these arguments and environment variables. */
internal typealias AgentLauncher = (folder: String, arguments: List<String>, variables: Map<String, String>) -> Process

/** A program that reads and writes one JSON object per line. */
internal class JsonProcess(private val process: Process, private val cancellation: Cancellation, private val log: () -> String) : Closeable {
    private val output = process.outputStream.bufferedWriter()
    private val input = process.inputStream.bufferedReader()

    @Synchronized fun send(json: JSONObject) { output.write(json.toString()); output.write("\n"); output.flush() }
    fun read(): JSONObject {
        while (true) {
            val line = input.readLine()
            cancellation.check()
            if (line == null) throw IOException("The agent program ended early. ${log().trim().takeLast(400)}".trim())
            if (line.startsWith("{")) runCatching { JSONObject(line) }.getOrNull()?.let { return it }
        }
    }
    /** Stop is pressed on the main thread, so the program is told, and ended if need be, from another one. */
    fun onStop(tell: () -> Unit) = cancellation.onCancel { thread { runCatching(tell); end(5) } }
    override fun close() { runCatching { output.close() }; end(5) }
    private fun end(seconds: Long) {
        if (process.waitFor(seconds, TimeUnit.SECONDS)) return
        process.destroy()
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

/** What Claude Code and Codex share: one program run per turn, and questions before the agent acts. */
internal abstract class CliAgent(private val onQuestion: (AgentQuestion) -> String?, private val onSession: (String) -> Unit, private val launch: AgentLauncher, private val log: () -> String) : ChatBackend {
    protected inner class Turn(val request: ChatRequest, val cancellation: Cancellation, val onEvent: (GenerationEvent) -> Unit) {
        val account = request.account
        val message = request.messages.lastOrNull { it.role == "user" } ?: throw IOException("Write a message first.")
        /** The folder is part of the session: both programs find a session again only from there. */
        val session = account.sessionId.substringBefore(' ')
        val folder = if (session.isEmpty()) account.directory.ifBlank { "/workspace" } else account.sessionId.substringAfter(' ', "/workspace")
        val instructions = "${OpenCodeBackend.PROJECT_RULES}\n\n${request.profile.systemPrompt}".trim()
        val text = if (session.isEmpty()) OpenCodeBackend.handoff(request.messages.dropLast(1)) + message.content else message.content
        val answer = StringBuilder()
        private var allowAll = !account.askFirst

        fun started(id: String) { if (id.isNotEmpty() && id != session) onSession("$id $folder") }
        fun forget() = onSession("")
        fun emit(text: String) { answer.append(text); onEvent(GenerationEvent(text = text)) }
        fun paragraph() { if (answer.isNotBlank()) emit("\n\n") }
        fun tool(name: String, summary: String, done: Boolean, subagent: Boolean = false) = onEvent(GenerationEvent(
            status = if (done) "$name finished" else name + summary.lineSequence().first().take(200).let { if (it.isBlank()) "" else ": $it" },
            kind = if (subagent) GenerationEventKind.SUBAGENT else GenerationEventKind.TOOL, toolName = name, toolSummary = summary.take(8000), toolDone = done))
        fun ask(question: AgentQuestion): String? = onQuestion(question).also { cancellation.check() }
        fun allowed(text: String): Boolean {
            if (allowAll) return true
            val value = ask(AgentQuestion(text.take(12_000), listOf("Allow once", ALL, "Deny")))
            if (value == ALL) allowAll = true
            return value == ALL || value == "Allow once"
        }
        /** Asks one question of the agent; several choices come back as separate entries, null means no answer. */
        fun choose(text: String, options: List<JSONObject>, multiple: Boolean, own: Boolean): List<String>? {
            val labels = options.map { o -> o.optString("label") + o.text("description").let { if (it.isBlank()) "" else ": $it" } }
            fun label(shown: String) = options[labels.indexOf(shown)].optString("label")
            if (multiple) return JSONArray(ask(AgentQuestion(text, labels, multiSelect = true)) ?: return null).strings().map(::label)
            val value = ask(AgentQuestion(text, if (labels.isEmpty()) labels else labels + if (own) listOf(OWN) else emptyList())) ?: return null
            if (value in labels) return listOf(label(value))
            return listOf(if (labels.isNotEmpty() && value == OWN) ask(AgentQuestion(text, emptyList())) ?: return null else value)
        }
        fun result() = answer.toString().trim().ifEmpty { "The agent finished without a message." }
    }

    protected fun open(folder: String, arguments: List<String>, cancellation: Cancellation, variables: Map<String, String> = emptyMap()) = launch(folder, arguments, variables).let { process ->
        JsonProcess(process, cancellation, log)
    }
    /** For sign-in, which is plain text. */
    protected fun run(arguments: List<String>) = launch("/workspace", arguments, emptyMap())

    /** Images as [image] makes them, and text files as text. */
    protected fun attachments(message: ChatMessage, image: (type: String, data: String) -> JSONObject): List<JSONObject> = message.attachments.map { a ->
        val file = File(a.path)
        require(file.isFile) { "Attachment ${a.name} is no longer available. Attach it again." }
        require(file.length() <= 10L * 1024 * 1024) { "Attachment ${a.name} must be 10 MB or smaller." }
        val bytes = file.readBytes()
        if (a.mimeType.startsWith("image/")) return@map image(a.mimeType, Base64.getEncoder().encodeToString(bytes))
        require(0.toByte() !in bytes.take(8000)) { "This agent takes images and text files. Put ${a.name} into the project instead." }
        JSONObject().put("type", "text").put("text", "Attached file ${a.name}:\n\n${bytes.toString(Charsets.UTF_8)}")
    }

    private companion object {
        const val ALL = "Allow everything until this answer ends"
        const val OWN = "Type my own answer"
    }
}

/** Claude Code through its line protocol, the one its own SDK uses. */
internal class ClaudeBackend(onQuestion: (AgentQuestion) -> String? = { null }, onSession: (String) -> Unit = {}, log: () -> String = { "" }, launch: AgentLauncher) : CliAgent(onQuestion, onSession, launch, log) {

    override fun generate(request: ChatRequest, cancellation: Cancellation, onEvent: (GenerationEvent) -> Unit): String = with(Turn(request, cancellation, onEvent)) {
        val arguments = BASE + listOfNotNull(
            session.ifEmpty { null }?.let { listOf("--resume", it) }, account.model.ifBlank { null }?.let { listOf("--model", it) },
            request.profile.reasoningEffort.takeIf { it in EFFORTS }?.let { listOf("--effort", it) },
            listOf("--append-system-prompt", instructions)).flatten()
        open(folder, arguments, cancellation, key(account)).use { program ->
            program.onStop { program.send(JSONObject().put("type", "control_request").put("request_id", "stop").put("request", JSONObject().put("subtype", "interrupt"))) }
            val content = JSONArray(attachments(message) { type, data -> JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", type).put("data", data)) })
            content.put(JSONObject().put("type", "text").put("text", text))
            program.send(JSONObject().put("type", "user").put("message", JSONObject().put("role", "user").put("content", content)))
            val tools = mutableMapOf<String, Pair<String, String>>()
            while (true) {
                val line = program.read()
                when (line.optString("type")) {
                    "system" -> when (line.optString("subtype")) {
                        "init" -> started(line.optString("session_id"))
                        "api_retry" -> onEvent(GenerationEvent(status = "Claude returned an error. The agent is trying again."))
                        "status" -> if (line.optString("status") == "compacting") onEvent(GenerationEvent(status = "The agent is compacting the session."))
                    }
                    "stream_event" -> if (line.text("parent_tool_use_id").isEmpty()) {
                        val event = line.optJSONObject("event") ?: continue
                        val delta = event.optJSONObject("delta")
                        if (event.optJSONObject("content_block")?.optString("type") == "text") paragraph()
                        when (delta?.optString("type")) {
                            "text_delta" -> emit(delta.optString("text"))
                            "thinking_delta" -> onEvent(GenerationEvent(reasoning = delta.optString("thinking")))
                        }
                    }
                    "assistant" -> line.optJSONObject("message")?.optJSONArray("content").objects().filter { it.optString("type") == "tool_use" && it.optString("name") != ASK }.forEach {
                        val name = it.optString("name"); val summary = OpenCodeBackend.toolInput(name, it.optJSONObject("input") ?: JSONObject())
                        tools[it.optString("id")] = name to summary
                        tool(name, summary, false, name in SUBAGENTS)
                    }
                    "user" -> line.optJSONObject("message")?.optJSONArray("content").objects().filter { it.optString("type") == "tool_result" }.forEach {
                        val (name, summary) = tools.remove(it.optString("tool_use_id")) ?: return@forEach
                        val output = it.optJSONArray("content")?.objects()?.joinToString("\n") { part -> part.text("text") } ?: it.text("content")
                        tool(name, listOf(summary, (if (it.optBoolean("is_error")) "Failed: " else "") + output.trim()).filter { t -> t.isNotBlank() }.joinToString("\n"), true, name in SUBAGENTS)
                    }
                    "control_request" -> {
                        val answer = line.optJSONObject("request")?.takeIf { it.optString("subtype") == "can_use_tool" }?.let { permission(it) }
                        val response = JSONObject().put("request_id", line.optString("request_id"))
                        if (answer == null) response.put("subtype", "error").put("error", "BlindPilot does not support this request.") else response.put("subtype", "success").put("response", answer)
                        program.send(JSONObject().put("type", "control_response").put("response", response))
                    }
                    "result" -> {
                        line.optJSONObject("usage")?.let { u ->
                            val input = u.optLong("input_tokens") + u.optLong("cache_creation_input_tokens") + u.optLong("cache_read_input_tokens"); val output = u.optLong("output_tokens")
                            if (input + output > 0) onEvent(GenerationEvent(usage = TurnUsage(input, output, input + output)))
                        }
                        val final = line.text("result")
                        if (line.optBoolean("is_error") || line.optString("subtype") != "success") {
                            val problem = final.ifBlank { line.optJSONArray("errors").strings().joinToString("\n") }
                            if ("No conversation found" in problem) { forget(); throw IllegalStateException("Claude Code no longer has this session. Send your message again to start a new one from this conversation.") }
                            throw IllegalStateException(if ("/login" in problem) "Claude Code is not signed in. Open Menu, Coding agent, Sign in." else problem.ifBlank { "The agent stopped with an error." }.take(800))
                        }
                        // Commands such as /compact answer only here.
                        if (answer.isBlank()) emit(final)
                        return if (answer.isBlank() && message.content.trim() == "/compact") "The session is compacted." else result()
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
    }

    private fun Turn.permission(request: JSONObject): JSONObject {
        val name = request.optString("tool_name")
        val input = request.optJSONObject("input") ?: JSONObject()
        fun deny(reason: String) = JSONObject().put("behavior", "deny").put("message", reason)
        if (name == ASK) {
            val answers = JSONObject()
            for (question in input.optJSONArray("questions").objects()) {
                val chosen = choose(question.optString("question"), question.optJSONArray("options").objects(), question.optBoolean("multiSelect"), own = true) ?: return deny("The user did not answer.")
                answers.put(question.optString("question"), chosen.joinToString(", "))
            }
            input.put("answers", answers)
        } else if (!allowed(permissionText(name, input, request.text("description")))) return deny("The user did not allow this.")
        return JSONObject().put("behavior", "allow").put("updatedInput", input)
    }

    override fun models(account: Account, cancellation: Cancellation): List<String> = open("/workspace", BASE, cancellation, key(account)).use { program ->
        program.send(JSONObject().put("type", "control_request").put("request_id", "models").put("request", JSONObject().put("subtype", "initialize")))
        while (true) {
            val line = program.read()
            if (line.optString("type") == "control_response") return line.optJSONObject("response")?.optJSONObject("response")?.optJSONArray("models").objects().map { it.optString("value") }
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    /** Shows the sign-in page, asks for the code it ends with, and returns when Claude Code has stored the account. */
    fun signIn(cancellation: Cancellation, show: (String) -> Unit, code: () -> String?) {
        val process = run(listOf("auth", "login"))
        cancellation.onCancel { process.destroy() }
        try {
            val input = process.inputStream.bufferedReader()
            while (true) {
                val line = input.readLine() ?: throw IOException("Claude Code did not start its sign-in.")
                cancellation.check()
                show(Regex("https://\\S+").find(line)?.value ?: continue)
                break
            }
            val entered = code()?.trim().orEmpty()
            require(entered.isNotEmpty()) { "Sign-in cancelled." }
            process.outputStream.bufferedWriter().apply { write("$entered\n"); flush() }
            // A wrong code is asked for again, so waiting for ever would not help.
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) throw IOException("Claude did not accept the code. Copy all of it, including the # in the middle, and try again.")
        } finally { process.destroy() }
    }
    fun signOut() { run(listOf("auth", "logout")).apply { if (!waitFor(30, TimeUnit.SECONDS)) destroy() } }

    private fun key(account: Account) = if (account.apiKey.isBlank()) emptyMap() else mapOf("ANTHROPIC_API_KEY" to account.apiKey)

    companion object {
        private const val ASK = "AskUserQuestion"
        private val SUBAGENTS = setOf("Task", "Agent")
        private val EFFORTS = setOf("low", "medium", "high", "xhigh", "max")
        /** Only the user's settings: a project's own could allow tools or start programs without asking. */
        private val BASE = listOf("-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
            "--permission-prompt-tool", "stdio", "--permission-mode", "default", "--setting-sources", "user")

        internal fun permissionText(name: String, input: JSONObject, description: String): String {
            val path = input.text("file_path").ifBlank { input.text("notebook_path") }
            fun lines(word: String, text: String) = text.trimEnd('\n').lines().joinToString("\n") { "$word: $it" }
            return when (name) {
                "Bash" -> "The agent wants to run this command:\n${input.text("command")}" + if (description.isBlank()) "" else "\n\nIts reason: $description"
                "Write" -> "The agent wants to write $path with this content:\n\n${input.text("content")}"
                "Edit" -> "The agent wants to change $path${if (input.optBoolean("replace_all")) ", everywhere this text occurs" else ""}.\n\n${lines("Removed", input.text("old_string"))}\n${lines("Added", input.text("new_string"))}"
                "Read" -> "The agent wants to read $path, outside the project."
                else -> "The agent wants to use $name:\n${input.toString(2)}"
            }
        }
    }
}

/** Codex through its app server. */
internal class CodexBackend(onQuestion: (AgentQuestion) -> String? = { null }, onSession: (String) -> Unit = {}, log: () -> String = { "" }, launch: AgentLauncher) : CliAgent(onQuestion, onSession, launch, log) {
    private class Server(val program: JsonProcess) : Closeable by program {
        private var number = 0
        fun notify(method: String) = program.send(JSONObject().put("method", method))
        fun send(method: String, parameters: JSONObject): Int { program.send(JSONObject().put("id", ++number).put("method", method).put("params", parameters)); return number }
        fun call(method: String, parameters: JSONObject = JSONObject()): JSONObject {
            val id = send(method, parameters)
            while (true) { val line = program.read(); if (!line.has("method") && line.optInt("id", -1) == id) return result(line) }
        }
        fun result(line: JSONObject): JSONObject {
            line.optJSONObject("error")?.let { throw IllegalStateException(it.text("message").ifBlank { "Codex returned an error." }.take(800)) }
            return line.optJSONObject("result") ?: JSONObject()
        }
    }
    private fun serve(folder: String, cancellation: Cancellation) = Server(open(folder, listOf("app-server"), cancellation)).also { server ->
        try {
            server.call("initialize", JSONObject().put("clientInfo", JSONObject().put("name", "blindpilot").put("version", "1")))
            server.notify("initialized")
        } catch (e: Exception) { server.close(); throw e }
    }

    override fun generate(request: ChatRequest, cancellation: Cancellation, onEvent: (GenerationEvent) -> Unit): String = with(Turn(request, cancellation, onEvent)) {
        serve(folder, cancellation).use { server ->
            if (server.call("account/read").let { it.isNull("account") && it.optBoolean("requiresOpenaiAuth") }) throw IllegalStateException("Codex is not signed in. Open Menu, Coding agent, Sign in.")
            // A thread that starts with write access marks the project as trusted, and a trusted project can start programs without asking.
            val settings = JSONObject().put("cwd", folder).put("approvalPolicy", policy(account)).put("sandbox", "read-only").put("developerInstructions", instructions)
            if (account.model.isNotBlank()) settings.put("model", account.model)
            val thread = try {
                (if (session.isEmpty()) server.call("thread/start", settings) else server.call("thread/resume", settings.put("threadId", session))).getJSONObject("thread").getString("id")
            } catch (e: IllegalStateException) {
                if (session.isEmpty() || "rollout" !in e.message.orEmpty() && "not found" !in e.message.orEmpty()) throw e
                forget(); throw IllegalStateException("Codex no longer has this session. Send your message again to start a new one from this conversation.")
            }
            started(thread)
            var turn = ""
            server.program.onStop { server.send("turn/interrupt", JSONObject().put("threadId", thread).put("turnId", turn)) }
            val sent = if (message.content.trim() == "/compact") server.send("thread/compact/start", JSONObject().put("threadId", thread)) else {
                val input = JSONArray(attachments(message) { type, data -> JSONObject().put("type", "image").put("url", "data:$type;base64,$data") }).put(JSONObject().put("type", "text").put("text", text))
                // Codex's own sandbox needs kernel features Android does not give apps, so every action is asked for instead.
                val start = JSONObject().put("threadId", thread).put("input", input).put("approvalPolicy", policy(account)).put("sandboxPolicy", JSONObject().put("type", "dangerFullAccess"))
                if (request.profile.reasoningEffort.isNotBlank()) start.put("effort", request.profile.reasoningEffort)
                server.send("turn/start", start)
            }
            val changes = mutableMapOf<String, String>()
            var total = 0L; var input = 0L; var output = 0L
            while (true) {
                val line = server.program.read()
                val method = line.optString("method")
                val data = line.optJSONObject("params") ?: JSONObject()
                if (method.isEmpty()) { if (line.optInt("id", -1) == sent) server.result(line); continue }
                if (line.has("id")) { server.program.send(JSONObject().put("id", line.get("id")).apply { reply(method, data, changes)?.let { put("result", it) } ?: put("error", JSONObject().put("code", -32601).put("message", "Not supported by BlindPilot")) }); continue }
                val item = data.optJSONObject("item")
                if (item?.optString("type") == "fileChange") changes[item.optString("id")] = changeText(item)
                if (data.optString("threadId") != thread) continue
                when (method) {
                    "turn/started" -> turn = data.optJSONObject("turn")?.optString("id").orEmpty()
                    "item/agentMessage/delta" -> emit(data.optString("delta"))
                    "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> onEvent(GenerationEvent(reasoning = data.optString("delta")))
                    "item/started", "item/completed" -> if (item != null) item(item, method == "item/completed")
                    "error" -> if (data.optBoolean("willRetry")) onEvent(GenerationEvent(status = "Codex returned an error. The agent is trying again."))
                    "thread/tokenUsage/updated" -> data.optJSONObject("tokenUsage")?.let { u ->
                        // Repeated unchanged when a turn ends early.
                        val now = u.optJSONObject("total")?.optLong("totalTokens") ?: 0
                        if (now != total) u.optJSONObject("last")?.let { input += it.optLong("inputTokens"); output += it.optLong("outputTokens") }
                        total = now
                    }
                    "turn/completed" -> {
                        if (input + output > 0) onEvent(GenerationEvent(usage = TurnUsage(input, output, input + output)))
                        val ended = data.optJSONObject("turn")
                        when (ended?.optString("status")) {
                            "failed" -> throw IllegalStateException(ended.optJSONObject("error")?.text("message").orEmpty().ifBlank { "The agent stopped with an error." }.take(800))
                            "interrupted" -> throw IllegalStateException("The agent was stopped.")
                        }
                        return if (message.content.trim() == "/compact" && answer.isBlank()) "The session is compacted." else result()
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") ""
        }
    }

    private fun policy(account: Account) = if (account.askFirst) "untrusted" else "never"

    private fun Turn.item(item: JSONObject, done: Boolean) {
        fun list(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString("\n")
        when (item.optString("type")) {
            "agentMessage" -> if (!done) paragraph()
            "commandExecution" -> tool("Command", list(item.text("command"), if (item.optString("status") == "declined") "Not allowed" else item.text("aggregatedOutput").trim(), if (done && item.optInt("exitCode") != 0) "Exit code ${item.optInt("exitCode")}" else ""), done)
            "fileChange" -> tool("File change", list(if (item.optString("status") == "declined") "Not allowed" else "", changeText(item)), done)
            "mcpToolCall" -> tool("${item.optString("server")} ${item.optString("tool")}", item.optJSONObject("error")?.text("message").orEmpty(), done)
            "webSearch" -> tool("Web search", item.text("query"), done)
            "collabAgentToolCall" -> tool("Subagent", item.text("prompt"), done, subagent = true)
        }
    }

    /** The answer to a request from Codex, or null for one this app does not know. */
    private fun Turn.reply(method: String, data: JSONObject, changes: Map<String, String>): JSONObject? {
        val reason = data.text("reason").let { if (it.isBlank()) "" else "\n\nIts reason: $it" }
        fun decision(text: String) = JSONObject().put("decision", if (allowed(text + reason)) "accept" else "decline")
        return when (method) {
            "item/commandExecution/requestApproval" -> decision("The agent wants to run this command:\n${data.text("command").ifBlank { "(not given)" }}\n\nIn the folder ${data.text("cwd")}")
            "item/fileChange/requestApproval" -> decision("The agent wants to change files.\n\n${changes[data.optString("itemId")] ?: "It did not say which."}")
            // Extra rights for the rest of a turn are never needed here: every action is asked for by itself.
            "item/permissions/requestApproval" -> JSONObject().put("permissions", JSONObject()).put("scope", "turn")
            "mcpServer/elicitation/request" -> JSONObject().put("action", "decline").put("content", JSONObject.NULL)
            "item/tool/requestUserInput" -> {
                val answers = JSONObject()
                for (question in data.optJSONArray("questions").objects()) {
                    val chosen = choose(question.optString("question"), question.optJSONArray("options").objects(), multiple = false, own = question.optBoolean("isOther")) ?: break
                    answers.put(question.optString("id"), JSONObject().put("answers", JSONArray(chosen)))
                }
                JSONObject().put("answers", answers)
            }
            else -> null
        }
    }

    override fun models(account: Account, cancellation: Cancellation): List<String> = serve("/workspace", cancellation).use { server ->
        server.call("model/list").optJSONArray("data").objects().filter { !it.optBoolean("hidden") }.map { it.optString("id") }
    }

    /** With a blank [key], signs in to ChatGPT in the browser; Codex itself waits for the page to come back. */
    fun signIn(key: String, cancellation: Cancellation, show: (String) -> Unit) = serve("/workspace", cancellation).use { server ->
        server.program.onStop {}
        val answer = server.call("account/login/start", if (key.isBlank()) JSONObject().put("type", "chatgpt") else JSONObject().put("type", "apiKey").put("apiKey", key))
        if (key.isBlank()) {
            show(answer.getString("authUrl"))
            while (true) {
                val line = server.program.read()
                if (line.optString("method") != "account/login/completed") continue
                val data = line.optJSONObject("params") ?: JSONObject()
                if (!data.optBoolean("success")) throw IllegalStateException(data.text("error").ifBlank { "ChatGPT sign-in did not finish." })
                break
            }
        }
    }
    fun signOut(cancellation: Cancellation) { serve("/workspace", cancellation).use { it.call("account/logout") } }

    companion object {
        internal fun changeText(item: JSONObject) = item.optJSONArray("changes").objects().joinToString("\n\n") { change ->
            val kind = change.optJSONObject("kind")?.optString("type").orEmpty()
            val lines = change.text("diff").trimEnd('\n').lines()
            val patch = when (kind) { "add" -> "@@ -0,0 +1 @@\n" + lines.joinToString("\n") { "+$it" }; "delete" -> "@@ -1 +0,0 @@\n" + lines.joinToString("\n") { "-$it" }; else -> change.text("diff") }
            val body = patch.lines().filter { !it.startsWith("+++") && !it.startsWith("---") }
            OpenCodeBackend.changeText(AgentChange(change.optString("path"), mapOf("add" to "added", "delete" to "deleted", "update" to "modified")[kind] ?: kind, body.count { it.startsWith("+") }, body.count { it.startsWith("-") }, patch))
        }
    }
}
