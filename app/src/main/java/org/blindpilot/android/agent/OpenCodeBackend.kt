package org.blindpilot.android.agent

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import org.blindpilot.android.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

data class AgentSession(val id: String, val title: String, val directory: String, val updated: Long, val running: Boolean, val parent: String)
data class AgentFile(val path: String, val directory: Boolean)
data class AgentChange(val file: String, val status: String, val additions: Int, val deletions: Int, val patch: String)
/** One way to sign in to a provider in the browser; [form] holds the questions it needs answered first. */
data class AgentSignIn(val id: String, val label: String, val form: JSONArray?)
data class AgentProvider(val id: String, val name: String, val connected: Boolean, val takesKey: Boolean, val signIns: List<AgentSignIn>)
data class McpServer(val name: String, val status: String, val error: String)

/** A question the agent asks. The answer is null when nobody answers, which the backend treats as a refusal. */
data class AgentQuestion(val text: String, val choices: List<String>, val multiSelect: Boolean = false)

/** The server answered with an error, so the request arrived. It is never repeated. */
class AgentHttpException(val status: Int, message: String) : IllegalStateException(message)

/**
 * Client for an OpenCode 2 server, on another computer or inside [LocalAgent].
 * Blocking: call it off the main thread, including [onQuestion].
 */
class OpenCodeBackend(
    private val onQuestion: (AgentQuestion) -> String? = { null },
    private val onSession: (String) -> Unit = {},
    /** Turns the on-device account into one with an address and password, starting its server first. */
    private val resolve: (Account, Cancellation) -> Account = { account, _ -> account },
    // The server sends a heartbeat every 15 seconds, so silence for 45 means the connection is gone.
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false).build(),
    private val reconnectDelayMs: Long = 2000,
) : ChatBackend {

    override fun generate(request: ChatRequest, cancellation: Cancellation, onEvent: (GenerationEvent) -> Unit): String =
        Turn(Api(resolve(request.account, cancellation), cancellation), request, cancellation, onEvent).run()

    override fun models(account: Account, cancellation: Cancellation): List<String> = with(open(account, cancellation)) {
        loaded(::models).map { it.optString("providerID") + "/" + it.optString("id") }
            .ifEmpty { throw IOException("The agent has no models yet. Open Menu, Coding agent, Model providers.") }
    }

    fun sessions(account: Account, cancellation: Cancellation): List<AgentSession> = with(open(account, cancellation)) {
        val active = objectAt("api/session/active").optJSONObject("data") ?: JSONObject()
        list("api/session", "limit" to "200", "order" to "desc").filter { it.optJSONObject("time")?.has("archived") != true }.map { session(it, active.has(it.optString("id"))) }
    }

    fun history(account: Account, sessionId: String, cancellation: Cancellation): List<ChatMessage> = with(open(account, cancellation)) {
        val rows = mutableListOf<JSONObject>()
        var cursor = ""
        do {
            val page = objectAt("api/session/$sessionId/message", *(if (cursor.isEmpty()) arrayOf("limit" to "200", "order" to "desc") else arrayOf("limit" to "200", "cursor" to cursor)))
            val data = page.optJSONArray("data").objects()
            rows += data
            val next = page.optJSONObject("cursor")?.text("next").orEmpty()
            val more = data.size == 200 && next.isNotEmpty() && next != cursor && rows.size < 2000
            cursor = next
        } while (more)
        transcript(rows.asReversed())
    }

    fun projects(account: Account, cancellation: Cancellation): List<String> = with(open(account, cancellation)) {
        list("api/project").mapNotNull { it.text("canonical").ifBlank { null } }.distinct()
    }
    fun agents(account: Account, cancellation: Cancellation): List<Pair<String, String>> = with(open(account, cancellation)) {
        loaded { list("api/agent", *place()) }.filter { !it.optBoolean("hidden") && it.optString("mode") != "subagent" }.map { it.optString("id") to it.text("description") }
    }
    fun commands(account: Account, cancellation: Cancellation): List<Pair<String, String>> = with(open(account, cancellation)) {
        loaded { list("api/command", *place()) }.map { it.optString("name") to it.text("description") }
    }
    fun changes(account: Account, cancellation: Cancellation): List<AgentChange> = with(open(account, cancellation)) {
        list("api/vcs/diff", "mode" to "working", *place()).map(::change)
    }
    fun files(account: Account, path: String, cancellation: Cancellation): List<AgentFile> = with(open(account, cancellation)) {
        list("api/fs/list", "path" to path, *place()).map { AgentFile(it.optString("path").trimEnd('/', '\\'), it.optString("type") == "directory") }
            .sortedWith(compareBy({ !it.directory }, { it.path.lowercase() }))
    }
    fun read(account: Account, path: String, cancellation: Cancellation): ByteArray = with(open(account, cancellation)) {
        call(request(url("api/fs/read", *place()).newBuilder().apply { path.split('/', '\\').forEach { addPathSegment(it) } }.build()).get().build()) { response ->
            val body = response.body ?: throw IOException("The file came back empty.")
            val source = body.source()
            require(!source.request(MAX_FILE + 1)) { "This file is larger than 5 MB." }
            source.readByteArray()
        }
    }
    fun shell(account: Account, sessionId: String, command: String, cancellation: Cancellation): String = with(open(account, cancellation)) {
        val before = list("api/session/$sessionId/message", "limit" to "1", "order" to "desc").firstOrNull()?.optString("id")
        post("api/session/$sessionId/shell", JSONObject().put("command", command))
        while (true) {
            cancellation.check()
            Thread.sleep(400)
            val row = list("api/session/$sessionId/message", "limit" to "20", "order" to "desc").takeWhile { it.optString("id") != before }
                .firstOrNull { it.optString("type") == "shell" && it.optString("command") == command } ?: continue
            if (row.optJSONObject("time")?.has("completed") == true) return shellText(row)
        }
        @Suppress("UNREACHABLE_CODE") ""
    }
    fun newSession(account: Account, cancellation: Cancellation): String = with(open(account, cancellation)) { create(null) }
    /** Ends the work a session is doing now, whoever started it. */
    fun interrupt(account: Account, sessionId: String, cancellation: Cancellation) = with(open(account, cancellation)) { send(request(url("api/session/$sessionId/interrupt")).post(EMPTY).build()) }
    fun rename(account: Account, sessionId: String, title: String, cancellation: Cancellation) = with(open(account, cancellation)) {
        send(request(url("api/session/$sessionId")).patch(JSONObject().put("title", title).toString().toRequestBody(JSON)).build())
    }
    fun delete(account: Account, sessionId: String, cancellation: Cancellation) = with(open(account, cancellation)) { send(request(url("api/session/$sessionId")).delete().build()) }

    fun providers(account: Account, cancellation: Cancellation): List<AgentProvider> = with(open(account, cancellation)) {
        loaded { list("api/integration", *place()) }.map { p ->
            val methods = p.optJSONArray("methods").objects()
            AgentProvider(p.optString("id"), p.optString("name"), (p.optJSONArray("connections")?.length() ?: 0) > 0, methods.any { it.optString("type") == "key" },
                methods.filter { it.optString("type") == "oauth" }.map { AgentSignIn(it.optString("id"), it.text("label").ifBlank { "Sign in with the browser" }, it.optJSONArray("form")) })
        }.filter { it.takesKey || it.signIns.isNotEmpty() }
            .sortedWith(compareBy({ !it.connected }, { it.name.lowercase() }))
    }
    fun connectProvider(account: Account, provider: String, key: String, cancellation: Cancellation) = with(open(account, cancellation)) {
        post("api/integration/$provider/connect/key", JSONObject().put("key", key))
    }
    /** Signs in to [provider] in the browser. [show] gets the page's address and what to do there. */
    fun signIn(account: Account, provider: String, method: AgentSignIn, cancellation: Cancellation, show: (String, String) -> Unit): Unit = with(open(account, cancellation)) {
        val answers = JSONObject()
        check(method.form.objects().all { formField(it, answers) { q -> onQuestion(q).also { cancellation.check() } } }) { "Sign-in cancelled." }
        val body = JSONObject().put("methodID", method.id)
        if (answers.length() > 0) body.put("answer", answers)
        val attempt = post("api/integration/$provider/connect/oauth", body).getJSONObject("data")
        val path = "api/integration/$provider/connect/oauth/${attempt.getString("attemptID")}"
        var complete = false
        try {
            show(attempt.getString("url"), attempt.text("instructions"))
            // The page ends at an address on the server's own computer, which a browser on this device cannot open.
            val paste = attempt.optBoolean("paste") && account.provider == Account.REMOTE_AGENT
            if (attempt.optString("mode") == "code" || paste) {
                val code = onQuestion(AgentQuestion(if (paste) "Sign in on the page that opened. It ends on a page that does not load. Copy that page's whole address and paste it here." else "Sign in on the page that opened, then paste the code it shows.\n${attempt.text("instructions")}", emptyList()))
                cancellation.check()
                check(!code.isNullOrBlank()) { "Sign-in cancelled." }
                post("$path/complete", JSONObject().put("code", code.trim()))
            }
            while (true) {
                cancellation.check()
                val state = objectAt(path).getJSONObject("data")
                when (state.optString("status")) {
                    "complete" -> { complete = true; return }
                    "failed" -> throw IllegalStateException(state.text("message").ifBlank { "Sign-in did not finish." })
                    "expired" -> throw IllegalStateException("The sign-in page expired. Try again.")
                }
                Thread.sleep(1500)
            }
        } finally { if (!complete) runCatching { client.newCall(request(url(path)).delete().build()).execute().close() } }
    }
    fun disconnectProvider(account: Account, provider: String, cancellation: Cancellation) = with(open(account, cancellation)) {
        list("api/credential").filter { it.optString("integrationID") == provider }.forEach { send(request(url("api/credential/${it.optString("id")}")).delete().build()) }
    }
    fun mcpServers(account: Account, cancellation: Cancellation): List<McpServer> = with(open(account, cancellation)) {
        list("api/mcp", *place()).map { val s = it.optJSONObject("status"); McpServer(it.optString("name"), s?.optString("status").orEmpty(), s?.text("error").orEmpty()) }
    }
    fun switchMcp(account: Account, name: String, on: Boolean, cancellation: Cancellation) = with(open(account, cancellation)) {
        send(request(url("api/experimental/mcp", *place()).newBuilder().addPathSegment(name).addPathSegment(if (on) "connect" else "disconnect").build()).post(EMPTY).build())
    }
    fun addMcp(account: Account, name: String, address: String, cancellation: Cancellation) = with(open(account, cancellation)) {
        val body = JSONObject().put("config", JSONObject().put("type", "remote").put("url", address))
        send(request(url("api/experimental/mcp", *place()).newBuilder().addPathSegment(name).build()).put(body.toString().toRequestBody(JSON)).build())
    }

    /** Opens a shell on the server. [onOutput] gets raw terminal text, [onEnd] one message when the shell or the connection ends. */
    fun terminal(account: Account, cancellation: Cancellation, onOutput: (String) -> Unit, onEnd: (String) -> Unit): AgentTerminal = with(open(account, cancellation)) {
        // A plain terminal: programs then print lines instead of drawing screens, which is what a screen reader can follow.
        val body = JSONObject().put("title", "BlindPilot").put("env", JSONObject().put("TERM", "dumb").put("PAGER", "cat").put("GIT_PAGER", "cat").put("NO_COLOR", "1"))
        val id = call(request(url("api/pty", *place())).post(once(body)).build()) { JSONObject(it.body!!.string()).getJSONObject("data").getString("id") }
        val address = url("api/pty/$id", *place())
        // Wide, so long lines are not cut into pieces.
        runCatching { send(request(address).put(JSONObject().put("size", JSONObject().put("rows", 50).put("cols", 500)).toString().toRequestBody(JSON)).build()) }
        val socket = client.newBuilder().pingInterval(30, TimeUnit.SECONDS).build().newWebSocket(request(address.newBuilder().addPathSegment("connect").addQueryParameter("cursor", "0").build()).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = onOutput(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); onEnd("The shell ended.") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = onEnd("The connection to the shell was lost. ${t.message.orEmpty()}".trim())
        })
        AgentTerminal(socket) { client.newCall(request(address).delete().build()).enqueue(IGNORE) }
    }

    private fun open(account: Account, cancellation: Cancellation) = Api(resolve(account, cancellation), cancellation)

    private inner class Api(val account: Account, val cancellation: Cancellation) {
        private val base = endpoint(account.baseUrl, account.allowHttp)
        private val authorization = Credentials.basic(account.username.ifBlank { "opencode" }, account.apiKey, Charsets.UTF_8)

        fun place(): Array<Pair<String, String>> = if (account.directory.isBlank()) emptyArray() else arrayOf("location[directory]" to account.directory)
        fun url(path: String, vararg query: Pair<String, String>): HttpUrl = base.newBuilder().addPathSegments(path).apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        fun request(url: HttpUrl): Request.Builder = Request.Builder().url(url).header("Authorization", authorization)
        fun newCall(request: Request): Call { cancellation.check(); return client.newCall(request).also { cancellation.onCancel(it::cancel) } }
        fun <T> call(request: Request, read: (Response) -> T): T = try {
            newCall(request).execute().use { response -> if (!response.isSuccessful) throw failure(response); read(response) }
        } catch (e: IOException) {
            cancellation.check()
            throw IOException("Cannot reach the OpenCode server: ${e.message}", e)
        }
        fun failure(response: Response): AgentHttpException {
            val text = runCatching { JSONObject(response.peekBody(65536).string()).text("message") }.getOrDefault("")
            return AgentHttpException(response.code, when (response.code) {
                401, 403 -> "The OpenCode server refused the user name or password."
                404 -> text.ifBlank { "The OpenCode server does not know this address. BlindPilot needs OpenCode 2 or later." }
                else -> text.ifBlank { "The OpenCode server answered HTTP ${response.code}." }
            }.take(600))
        }
        fun send(request: Request) = call(request) { }
        fun post(path: String, body: JSONObject): JSONObject = call(request(url(path)).post(once(body)).build()) { it.body?.string().orEmpty().let { t -> if (t.isBlank()) JSONObject() else JSONObject(t) } }
        private fun body(path: String, query: Array<out Pair<String, String>>) = call(request(url(path, *query)).get().build()) { response ->
            val text = response.body?.string().orEmpty().trim()
            // OpenCode 1 serves its web page for addresses it does not know.
            if (!text.startsWith("{") && !text.startsWith("[")) throw IllegalStateException("This is not an OpenCode 2 server. BlindPilot needs OpenCode 2 or later.")
            text
        }
        fun objectAt(path: String, vararg query: Pair<String, String>) = JSONObject(body(path, query))
        fun list(path: String, vararg query: Pair<String, String>): List<JSONObject> = body(path, query).let { if (it.startsWith("[")) JSONArray(it) else JSONObject(it).optJSONArray("data") }.objects()
        /** A server that has just started answers with an empty list until its catalogue is loaded. */
        fun loaded(read: () -> List<JSONObject>): List<JSONObject> {
            repeat(20) { read().let { if (it.isNotEmpty()) return it }; cancellation.check(); Thread.sleep(500) }
            return emptyList()
        }
        fun models() = list("api/model", *place()).filter { it.optBoolean("enabled", true) }
        fun session(json: JSONObject, running: Boolean) = AgentSession(json.optString("id"), json.text("title").ifBlank { "Untitled session" },
            json.optJSONObject("location")?.text("directory").orEmpty(), json.optJSONObject("time")?.optLong("updated") ?: 0, running, json.text("parentID"))

        fun create(model: JSONObject?): String {
            // The server accepts a session in a missing folder and fails later, so ask first.
            if (account.directory.isNotBlank()) list("api/fs/list", *place())
            val body = JSONObject()
            if (account.directory.isNotBlank()) body.put("location", JSONObject().put("directory", account.directory))
            if (account.agent.isNotBlank()) body.put("agent", account.agent)
            if (model != null) body.put("model", model)
            // OpenCode allows everything by default. Asking first is the safe default here.
            if (account.askFirst) body.put("permissions", JSONArray(listOf("shell", "edit", "external_directory").map { JSONObject().put("action", it).put("resource", "*").put("effect", "ask") }))
            return post("api/session", body).getJSONObject("data").getString("id")
        }
        fun modelBody(effort: String): JSONObject? {
            if ('/' !in account.model) return null
            val provider = account.model.substringBefore('/')
            val id = account.model.substringAfter('/')
            val body = JSONObject().put("providerID", provider).put("id", id)
            // An unknown variant fails the whole turn, so send the effort only when the model has it.
            if (effort.isNotBlank() && models().any { it.optString("id") == id && it.optString("providerID") == provider && it.optJSONArray("variants").objects().any { v -> v.optString("id") == effort } }) body.put("variant", effort)
            return body
        }
    }

    /** Asks one field and stores its answer. False when the user cancels. */
    private fun formField(field: JSONObject, answers: JSONObject, ask: (AgentQuestion) -> String?): Boolean {
        val key = field.optString("key")
        val shown = field.optJSONArray("when").objects().all { (answers.opt(it.optString("key"))?.toString() == it.opt("value")?.toString()) == (it.optString("op") == "eq") }
        if (field.optBoolean("hidden") || !shown) return true
        val text = listOf(field.text("title"), field.text("description"), field.text("url")).filter { it.isNotBlank() }.joinToString("\n").ifBlank { "The agent needs your answer." }
        val options = field.optJSONArray("options").objects()
        val labels = options.map { o -> o.optString("label") + o.text("description").let { if (it.isBlank()) "" else ": $it" } }
        when (field.optString("type")) {
            "external" -> return ask(AgentQuestion(text, listOf("Done"))) != null
            "boolean" -> answers.put(key, (ask(AgentQuestion(text, listOf("Yes", "No"))) ?: return false) == "Yes")
            "multiselect" -> {
                val chosen = JSONArray(ask(AgentQuestion(text, labels, multiSelect = true)) ?: return false).strings()
                answers.put(key, JSONArray(chosen.map { options[labels.indexOf(it)].optString("value") }))
            }
            else -> {
                val own = "Type my own answer"
                var value = ask(AgentQuestion(text, if (options.isEmpty()) emptyList() else labels + if (field.optBoolean("custom")) listOf(own) else emptyList())) ?: return false
                val index = labels.indexOf(value)
                if (index >= 0) value = options[index].optString("value")
                else if (options.isNotEmpty() && value == own) value = ask(AgentQuestion(text, emptyList())) ?: return false
                if (value.isNotBlank()) answers.put(key, when (field.optString("type")) {
                    "integer" -> requireNotNull(value.trim().toLongOrNull()) { "The agent asked for a whole number." }
                    "number" -> requireNotNull(value.trim().toDoubleOrNull()) { "The agent asked for a number." }
                    else -> value
                })
            }
        }
        return true
    }

    /** One prompt and everything the agent does until it is idle again. */
    private inner class Turn(val api: Api, val request: ChatRequest, val cancellation: Cancellation, val onEvent: (GenerationEvent) -> Unit) {
        private var session = request.account.sessionId
        private val answer = StringBuilder()
        private var promptId = ""
        private var submitted = request.follow
        private var finished = false
        private var refused = false
        private var input = 0L
        private var output = 0L
        private var cost = 0.0
        private val tools = mutableMapOf<String, Pair<String, String>>()
        private val changed = linkedSetOf<String>()
        private val answered = mutableSetOf<String>()

        fun run(): String {
            if (request.follow) return watch { throw IllegalStateException("There is nothing to send while following a session.") }
            val message = request.messages.lastOrNull { it.role == "user" } ?: throw IOException("Write a message first.")
            val model = api.modelBody(request.profile.reasoningEffort)
            val fresh = session.isBlank()
            if (fresh) { session = api.create(model); onSession(session) }
            else {
                if (model != null) api.post("api/session/$session/model", JSONObject().put("model", model))
                if (request.account.agent.isNotBlank()) api.post("api/session/$session/agent", JSONObject().put("agent", request.account.agent))
            }
            // Optional: an older or newer server without this experimental address still answers.
            val instructions = if (request.account.provider == Account.LOCAL_AGENT) "$PROJECT_RULES\n\n${request.profile.systemPrompt}".trim() else request.profile.systemPrompt
            if (instructions.isNotBlank()) try {
                api.send(api.request(api.url("api/experimental/session/$session/instructions/entries/blindpilot"))
                    .put(JSONObject().put("value", instructions).toString().toRequestBody(JSON)).build())
            } catch (_: AgentHttpException) { }
            cancellation.onCancel {
                // Asynchronous: Stop is pressed on the main thread.
                client.newCall(api.request(api.url("api/session/$session/interrupt")).post(EMPTY).build()).enqueue(IGNORE)
            }
            return watch { submit(message, if (fresh) handoff(request.messages.dropLast(1)) else "") }
        }

        private fun watch(submit: () -> Unit): String {
            var failures = 0
            while (!finished) {
                val before = answer.length
                try { stream(submit) } catch (e: IOException) {
                    cancellation.check()
                    if (!submitted) throw e
                    if (answer.length > before) failures = 0
                    if (++failures > RECONNECTS) throw IOException("The connection to the agent was lost. It may still be working: open the session again from Menu, Coding agent, Sessions.")
                    onEvent(GenerationEvent(status = "Connection to the agent lost. Reconnecting, attempt $failures of $RECONNECTS."))
                    val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(reconnectDelayMs)
                    while (System.nanoTime() < until) { cancellation.check(); Thread.sleep(minOf(100, reconnectDelayMs)) }
                }
            }
            if (input + output > 0) onEvent(GenerationEvent(usage = TurnUsage(input, output, input + output, cost.takeIf { it > 0 })))
            if (changed.isNotEmpty()) onEvent(GenerationEvent(kind = GenerationEventKind.TOOL, toolName = "Changed files", toolSummary = changed.joinToString("\n"), toolDone = true))
            // The server's own copy is complete even when part of the stream was missed.
            val text = runCatching { saved() }.getOrDefault("").ifBlank { answer.toString() }.trim()
            val note = if (refused) "The agent stopped because you did not allow a request." else ""
            return listOf(text, note).filter { it.isNotEmpty() }.joinToString("\n\n").ifEmpty { "The agent finished without a message." }
        }

        private fun submit(message: ChatMessage, handoff: String) {
            val text = message.content.trim()
            val command = text.substringBefore(' ').substringBefore('\n').removePrefix("/")
            submitted = true
            val files = JSONArray(message.attachments.map { a ->
                val file = File(a.path)
                require(file.isFile) { "Attachment ${a.name} is no longer available. Attach it again." }
                require(file.length() <= 20L * 1024 * 1024) { "Attachment ${a.name} must be 20 MB or smaller." }
                JSONObject().put("name", a.name).put("uri", "data:${a.mimeType};base64," + Base64.getEncoder().encodeToString(file.readBytes()))
            })
            try {
                if (text == "/compact") api.post("api/session/$session/compact", JSONObject())
                else if (text.startsWith("/") && api.list("api/command", *api.place()).any { it.optString("name") == command })
                    api.post("api/session/$session/command", JSONObject().put("name", command).put("text", text.removePrefix("/$command").trim()).put("files", files))
                else promptId = api.post("api/session/$session/prompt", JSONObject().put("text", handoff + message.content).put("files", files)).optJSONObject("data")?.optString("id").orEmpty()
            } catch (e: IOException) {
                // It may have arrived. Sending it twice could repeat commands, so report instead.
                throw IllegalStateException("The connection failed while sending. Check the session before you send again. ${e.message}")
            }
        }

        private fun stream(submit: () -> Unit) {
            api.newCall(api.request(api.url("api/event")).header("Accept", "text/event-stream").build()).execute().use { response ->
                if (!response.isSuccessful) throw api.failure(response)
                val source = response.body?.source() ?: throw IOException("The event stream was empty.")
                val data = StringBuilder()
                while (!finished) {
                    cancellation.check()
                    val line = source.readUtf8Line() ?: throw IOException("The event stream closed.")
                    if (line.startsWith("data:")) data.append(line.substring(5).removePrefix(" ")).append('\n')
                    else if (line.isEmpty() && data.isNotEmpty()) {
                        val event = JSONObject(data.toString())
                        data.clear()
                        if (event.optString("type") == "server.connected") { if (submitted) reconcile() else submit() }
                        else handle(event.optString("type"), event.optJSONObject("data") ?: JSONObject())
                    }
                }
            }
        }

        /** The stream has no replay: after a reconnect, ask for what was missed. */
        private fun reconcile() {
            api.list("api/session/$session/permission").forEach(::permission)
            api.list("api/session/$session/form").forEach(::form)
            if (api.objectAt("api/session/active").optJSONObject("data")?.has(session) == true) { onEvent(GenerationEvent(status = if (request.follow) "Following. The agent is working." else "Reconnected. The agent is still working.")); return }
            val idle = api.list("api/session/$session/message", "limit" to "1", "order" to "desc").firstOrNull { it.optString("type") == "idle" }
            if (idle?.optString("outcome") == "failed") throw IllegalStateException(errorText(idle))
            finished = true
        }

        private fun handle(type: String, data: JSONObject) {
            val owner = data.optString("sessionID").ifBlank { data.optJSONObject("form")?.optString("sessionID").orEmpty() }
            if (owner != session) {
                // Subagents run in sessions of their own, and their requests block this one.
                if (type == "permission.asked" && child(owner)) permission(data)
                if (type == "form.created" && child(owner)) form(data.getJSONObject("form"))
                return
            }
            when (type) {
                "session.text.started" -> if (answer.isNotBlank()) emit("\n\n")
                "session.text.delta" -> emit(data.optString("delta"))
                "session.reasoning.delta" -> onEvent(GenerationEvent(reasoning = data.optString("delta")))
                "session.tool.input.started" -> tools[data.optString("id")] = data.optString("name", "tool") to ""
                "session.tool.called" -> {
                    val id = data.optString("id")
                    val name = tools[id]?.first ?: "tool"
                    val summary = toolInput(name, data.optJSONObject("input") ?: JSONObject())
                    tools[id] = name to summary
                    tool(name, summary, done = false)
                }
                "session.tool.success", "session.tool.failed" -> {
                    val (name, summary) = tools.remove(data.optString("id")) ?: ("tool" to "")
                    val result = if (type.endsWith("failed")) "Failed: " + errorText(data) else data.optJSONArray("content").objects().joinToString("\n") { it.text("text") }
                    tool(name, listOf(summary, result.trim()).filter { it.isNotEmpty() }.joinToString("\n").take(8000), done = true)
                }
                "session.step.ended", "session.step.failed" -> {
                    data.optJSONObject("tokens")?.let { input += it.optLong("input"); output += it.optLong("output") }
                    cost += data.optDouble("cost", 0.0)
                    data.optJSONArray("files")?.let { for (i in 0 until it.length()) changed += it.optString(i) }
                }
                "session.retry.scheduled" -> onEvent(GenerationEvent(status = "The model provider returned an error. The agent is trying again."))
                "session.compaction.started" -> onEvent(GenerationEvent(status = "The agent is compacting the session."))
                "permission.asked" -> permission(data)
                "form.created" -> form(data.getJSONObject("form"))
                "session.execution.succeeded" -> finished = true
                "session.execution.interrupted" -> { cancellation.check(); if (!refused) throw IllegalStateException("The agent was stopped from another device."); finished = true }
                "session.execution.failed" -> throw IllegalStateException(errorText(data))
            }
        }

        private fun emit(text: String) { answer.append(text); onEvent(GenerationEvent(text = text)) }
        private fun tool(name: String, summary: String, done: Boolean) = onEvent(GenerationEvent(
            status = if (done) "$name finished" else name + summary.lineSequence().first().take(200).let { if (it.isBlank()) "" else ": $it" },
            kind = if (name == "subagent" || name == "task") GenerationEventKind.SUBAGENT else GenerationEventKind.TOOL, toolName = name, toolSummary = summary, toolDone = done))

        private fun child(id: String): Boolean {
            var current = id
            repeat(5) {
                if (current.isBlank()) return false
                current = try { api.objectAt("api/session/$current").optJSONObject("data")?.text("parentID").orEmpty() } catch (_: AgentHttpException) { return false }
                if (current == session) return true
            }
            return false
        }

        private fun ask(question: AgentQuestion): String? = onQuestion(question).also { cancellation.check() }
        /** The other computer may have answered already; that is not an error. */
        private fun reply(block: () -> Unit) = try { block() } catch (e: AgentHttpException) { if (e.status !in setOf(400, 404, 409)) throw e else Unit }

        private fun permission(data: JSONObject) {
            val id = data.optString("id")
            if (!answered.add(id)) return
            val path = "api/session/${data.optString("sessionID")}/permission/$id/reply"
            val always = "Always allow " + (data.optJSONArray("save").strings().joinToString().ifBlank { "this" })
            var decision = "reject"
            var answer = !request.follow
            try {
                val value = ask(AgentQuestion(permissionText(data), listOf("Allow once", always, "Deny")))
                decision = when (value) { "Allow once" -> "once"; always -> "always"; else -> "reject" }
                // Someone else is at the computer while this device only follows: closing the question leaves it to them.
                answer = value != null || !request.follow
            } finally {
                // A timed-out or failed question must not leave the agent waiting for ever.
                if (!cancellation.cancelled && answer) reply { api.post(path, JSONObject().put("decision", decision)) }
            }
            if (answer && decision == "reject") refused = true
        }

        private fun form(form: JSONObject) {
            val id = form.optString("id")
            if (!answered.add(id)) return
            val path = "api/session/${form.optString("sessionID")}/form/$id"
            val answers = JSONObject()
            var complete = false
            try {
                complete = form.optJSONArray("fields").objects().all { field -> formField(field, answers, ::ask) }
            } finally {
                if (!cancellation.cancelled && (complete || !request.follow)) reply {
                    if (complete) api.post("$path/reply", JSONObject().put("answer", answers)) else api.send(api.request(api.url(path)).delete().build())
                }
            }
        }

        private fun saved(): String = api.list("api/session/$session/message", "limit" to "200", "order" to "desc")
            .takeWhile { if (promptId.isBlank()) it.optString("type") != "user" else it.optString("id") != promptId }.asReversed()
            .filter { it.optString("type") == "assistant" }.joinToString("\n\n") { assistantText(it) }.trim()
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        /** On this device a project's settings are not loaded, and the agent would miss its instruction files with them. */
        internal const val PROJECT_RULES = "If the project folder has an AGENTS.md or CLAUDE.md file, read it before you work on the project."
        private val EMPTY = "{}".toRequestBody(JSON)
        private val IGNORE = object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) = response.close()
        }
        /** OkHttp repeats a request after a lost connection unless its body can be written only once. */
        private fun once(json: JSONObject): RequestBody {
            val text = json.toString().toRequestBody(JSON)
            return object : RequestBody() {
                override fun contentType() = text.contentType()
                override fun contentLength() = text.contentLength()
                override fun writeTo(sink: BufferedSink) = text.writeTo(sink)
                override fun isOneShot() = true
            }
        }
        private const val RECONNECTS = 6
        private const val MAX_FILE = 5L * 1024 * 1024
        private const val HANDOFF_LIMIT = 60_000

        /** HTTPS anywhere; plain HTTP only to this device, or to a private network when the user allows it. */
        fun endpoint(value: String, allowHttp: Boolean): HttpUrl {
            val text = value.trim().trimEnd('/')
            require(text.isNotEmpty()) { "Enter the address of the OpenCode server." }
            val url = requireNotNull((if ("://" in text) text else "http://$text").toHttpUrlOrNull()) { "Enter a valid address, such as http://192.168.1.10:4096." }
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null) { "Put the user name and password in their own fields, not in the address." }
            if (url.isHttps || url.host in LOOPBACK) return url
            require(isPrivateHost(url.host)) { "Addresses outside your own network need https://." }
            require(allowHttp) { "This address is not encrypted. Use https://, or allow unencrypted HTTP for this account." }
            return url
        }
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1")
        fun isPrivateHost(host: String): Boolean {
            if (host in LOOPBACK || host.endsWith(".local") || host.endsWith(".ts.net")) return true
            val parts = host.split('.').map { it.toIntOrNull() ?: return '.' !in host && ':' !in host }
            if (parts.size != 4) return false
            return parts[0] == 10 || parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31 || parts[0] == 100 && parts[1] in 64..127
        }

        /** What a session that starts mid-conversation needs to know, newest part kept. */
        internal fun handoff(earlier: List<ChatMessage>): String {
            if (earlier.isEmpty()) return ""
            val text = earlier.joinToString("\n\n") { "${it.role}: ${it.content}" }.takeLast(HANDOFF_LIMIT)
            return "This conversation started elsewhere. The earlier messages, for context only:\n\n$text\n\nEnd of the earlier messages. My new message:\n\n"
        }

        internal fun permissionText(data: JSONObject): String {
            val resources = data.optJSONArray("resources").strings()
            val files = data.optJSONObject("metadata")?.optJSONArray("files").objects().map(::change)
            val head = when (val action = data.optString("action")) {
                "shell" -> "The agent wants to run this command:\n" + resources.joinToString("\n")
                "edit" -> "The agent wants to change ${resources.joinToString()}."
                "external_directory" -> "The agent wants to use a folder outside the project:\n" + resources.joinToString("\n")
                else -> "The agent asks for permission: $action\n" + resources.joinToString("\n")
            }
            return listOf(head, data.text("message"), files.joinToString("\n\n", transform = ::changeText)).filter { it.isNotBlank() }.joinToString("\n\n").take(12_000)
        }

        private fun change(json: JSONObject) = AgentChange(json.optString("file"), json.optString("status"), json.optInt("additions"), json.optInt("deletions"), json.text("patch"))
        /** A diff in words: line numbers and Added or Removed, never plus and minus signs alone. */
        fun changeText(change: AgentChange): String {
            val lines = mutableListOf("${change.file}, ${change.status}, ${change.additions} added, ${change.deletions} removed")
            var old = 0; var new = 0; var inside = false
            for (line in change.patch.lineSequence()) {
                val hunk = Regex("@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*").matchEntire(line)
                when {
                    hunk != null -> { old = hunk.groupValues[1].toInt(); new = hunk.groupValues[2].toInt(); inside = true; lines += "From line ${maxOf(new, 1)}:" }
                    !inside || line.startsWith("\\") -> {}
                    line.startsWith("+") -> lines += "Added ${new++}: ${line.substring(1)}"
                    line.startsWith("-") -> lines += "Removed ${old++}: ${line.substring(1)}"
                    line.startsWith(" ") -> { lines += "Unchanged $new: ${line.substring(1)}"; old++; new++ }
                }
            }
            return lines.joinToString("\n")
        }

        internal fun toolInput(name: String, input: JSONObject): String {
            input.optJSONArray("todos")?.let { todos -> return todos.objects().joinToString("\n") { "${it.text("status").replace('_', ' ')}: ${it.text("content")}" } }
            if (name == "question") return ""
            return listOf("description", "command", "path", "filePath", "file_path", "pattern", "url", "query").mapNotNull { input.text(it).ifBlank { null } }.distinct().joinToString("\n")
        }
        private fun errorText(json: JSONObject) = json.optJSONObject("error")?.text("message").orEmpty().ifBlank { "The agent stopped with an error." }.take(800)
        private fun assistantText(row: JSONObject) = row.optJSONArray("content").objects().filter { it.optString("type") == "text" }.joinToString("\n\n") { it.text("text").trim() }
        private fun shellText(row: JSONObject) = "Command: ${row.optString("command")}\nExit code: ${row.opt("exit") ?: "none"}\n\n" + row.optJSONObject("output")?.text("output").orEmpty().trimEnd()

        internal fun transcript(rows: List<JSONObject>): List<ChatMessage> {
            val messages = mutableListOf<ChatMessage>()
            for (row in rows) {
                val (role, text) = when (row.optString("type")) {
                    "user" -> "user" to row.text("text")
                    "assistant" -> "assistant" to assistantText(row)
                    "shell" -> "assistant" to shellText(row)
                    else -> continue
                }
                if (text.isBlank()) continue
                val last = messages.lastOrNull()
                // One reply is several rows on the server, one per step.
                if (role == "assistant" && last?.role == role) messages[messages.lastIndex] = last.copy(content = last.content + "\n\n" + text)
                else messages += ChatMessage(role, text)
            }
            return messages
        }
    }
}

/** An open shell. Sending is safe from any thread. */
class AgentTerminal(private val socket: WebSocket, private val end: () -> Unit) {
    fun send(text: String): Boolean = socket.send(text)
    fun close() { socket.close(1000, null); end() }
}

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
internal fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map(::optString)
/** org.json turns a JSON null into the word null. */
internal fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)
