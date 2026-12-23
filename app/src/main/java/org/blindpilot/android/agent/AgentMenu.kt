package org.blindpilot.android.agent

import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import org.blindpilot.android.ChatController
import org.blindpilot.android.MainActivity
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.Cancellation
import org.blindpilot.android.core.ChatRequest
import java.text.DateFormat
import java.util.Date

/** Menu, Coding agent: everything about OpenCode except the chat itself. */
class AgentMenu(private val main: MainActivity) {
    private val controller get() = main.controller
    private val local get() = controller.localAgent

    /** The saved account, without a model chosen for one conversation. */
    private fun account(): Account? { main.reloadAccounts(); return main.currentAccount()?.takeIf { it.isAgent }?.let { a -> main.store.accounts().find { it.id == a.id } } }
    /** Files, changes and the terminal come from the OpenCode server, also for the other agents on this device. */
    private fun server(account: Account) = if (account.isOpenCode) account else account.copy(provider = Account.LOCAL_AGENT)
    private fun work(label: String, account: Account, operation: (OpenCodeBackend, Cancellation) -> String) = main.task(label) { cancel ->
        try { controller.kept(cancel) { operation(controller.agent(account, cancel), cancel) } } finally { if (account.provider == Account.LOCAL_AGENT) controller.idleAgent() }
    }

    fun show() {
        val account = account()
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (account != null) {
            if (account.isOpenCode) entries += "Sessions" to { sessions(account) } else {
                entries += "Sign in" to { signIn(account) }
                entries += "Sign out" to { signOut(account) }
            }
            entries += listOf<Pair<String, () -> Unit>>(
                "Project folder: ${account.directory.ifBlank { "server default" }}" to { folder(account) },
                "Changed files" to { changes(server(account)) },
                "Browse project files" to { files(server(account), "") },
                "Terminal" to { main.startActivity(Intent(main, TerminalActivity::class.java).putExtra(TerminalActivity.EXTRA_ACCOUNT, account.id)) },
                "Open a web page the project serves" to { preview(account) },
            )
            if (account.isOpenCode) entries += listOf<Pair<String, () -> Unit>>(
                "Commands" to { commands(account) },
                "Run a shell command" to { shell(account) },
                "Agent: ${account.agent.ifBlank { "server default" }}" to { agents(account) },
                "Model providers" to { providers(account) },
                "MCP servers" to { mcp(account) },
            )
        }
        entries += "On this device" to ::device
        main.pick(if (account == null) "Coding agent. Choose a coding agent account for more" else "Coding agent, ${account.name}", entries.map { it.first }) { entries[it].second() }
    }

    fun edit(account: Account, name: View, nameText: () -> String, isNew: Boolean, save: (Account) -> Unit) {
        val remote = account.provider == Account.REMOTE_AGENT
        val address = main.input(account.baseUrl, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user = main.input(account.username.ifBlank { "opencode" })
        val password = main.input(account.apiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val folder = main.input(account.directory)
        val ask = CheckBox(main).apply { text = "New sessions ask before commands, file changes, and folders outside the project"; isChecked = account.askFirst }
        val http = CheckBox(main).apply { text = "Allow unencrypted HTTP to an address on my own network. Others on that network could read the password and the conversation; Tailscale addresses are encrypted by Tailscale."; isChecked = account.allowHttp }
        val fields = mutableListOf(name)
        if (remote) fields += listOf(
            TextView(main).apply { text = "On the computer, set OPENCODE_SERVER_PASSWORD and run: opencode serve --hostname 0.0.0.0 --port 4096. OpenCode 2 is required." },
            main.labeled("Server address, for example http://192.168.1.10:4096", address), http, main.labeled("User name", user), main.labeled("Password", password))
        val key = !account.isOpenCode && account.provider == Account.CLAUDE_AGENT
        if (key) fields += main.labeled("Anthropic API key, optional. Leave it empty to use Menu, Coding agent, Sign in", password)
        fields += listOf(main.labeled(if (remote) "Project folder on the computer, optional" else "Project folder, optional. /workspace holds your projects", folder), ask)
        main.form(if (isNew) "Add coding agent account" else "Edit ${account.name}", fields) {
            if (nameText().isBlank()) return@form "Enter an account name."
            val updated = account.copy(name = nameText().trim(), directory = folder.text.toString().trim(), askFirst = ask.isChecked, allowHttp = http.isChecked,
                baseUrl = if (remote) OpenCodeBackend.endpoint(address.text.toString(), http.isChecked).toString().trimEnd('/') else "",
                username = if (remote) user.text.toString().trim() else "", apiKey = if (remote || key) password.text.toString().trim() else "")
            if (remote && updated.apiKey.isEmpty()) return@form "Enter the server password. A server without one lets anyone on the network run commands on that computer."
            save(updated)
            null
        }
    }

    private fun sessions(account: Account): Unit = work("Loading sessions", account) { agent, cancel ->
        val sessions = agent.sessions(account, cancel)
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        main.ui {
            val labels = sessions.map { s -> s.title + (if (s.running) ", working" else "") + (if (s.parent.isEmpty()) "" else ", subagent") + ", ${s.directory.substringAfterLast('/').substringAfterLast('\\')}, ${date.format(Date(s.updated))}" }
            main.searchList("Agent sessions", labels, "New session" to main::newChat, actions = { i -> listOf<Pair<String, () -> Unit>>(
                "Open" to { open(account, sessions[i]) },
                "Stop its work" to { if (!sessions[i].running) main.say("This session is not working.") else main.confirm("Stop what ${sessions[i].title} is doing now? Completed actions are not undone.") { work("Stopping", account) { a, c -> a.interrupt(account, sessions[i].id, c); "The agent was stopped" } } },
                "Rename" to { main.textPrompt("Session title", sessions[i].title) { title -> work("Renaming", account) { a, c -> a.rename(account, sessions[i].id, title, c); "Session renamed" } } },
                "Delete" to { main.confirm("Delete ${sessions[i].title} from the server? This cannot be undone. Changed files stay changed.") { work("Deleting", account) { a, c -> a.delete(account, sessions[i].id, c); "Session deleted" } } },
            ) }) { open(account, sessions[it]) }
        }
        "${sessions.size} sessions"
    }

    private fun open(account: Account, session: AgentSession): Unit = work("Loading session history", account) { agent, cancel ->
        // The answer in progress arrives whole when it ends, so its first part is not stored.
        val history = agent.history(account, session.id, cancel).let { if (session.running) it.dropLastWhile { m -> m.role == "assistant" } else it }
        main.ui {
            main.store.saveAccount(account.copy(directory = session.directory))
            val id = main.store.newConversation(session.title.take(60), account.id, main.currentProfile().id)
            history.forEach { main.store.addMessage(id, it) }
            controller.setAgentSession(id, account, session.id)
            main.reloadAccounts()
            main.openConversation(id)
            if (session.running) controller.send(id, ChatRequest(main.store.accounts().first { it.id == account.id }, main.currentProfile(), emptyList(), follow = true), deviceActions = false, saveUser = false)
        }
        "Session opened with ${history.size} messages" + if (session.running) ". It is still working, and its answer appears here. Stop ends the following, not the work" else ""
    }

    private fun folder(account: Account) {
        fun use(directory: String) { main.store.saveAccount(account.copy(directory = directory)); main.reloadAccounts(); main.say("New chats work in ${directory.ifBlank { "the server's default folder" }}. This chat keeps its folder.") }
        fun choose(folders: List<String>) = main.pick("Project folder for new chats", folders + "Enter a folder" + "Server default") { i ->
            when (i) { folders.size -> main.textPrompt("Folder path", account.directory, ::use); folders.size + 1 -> use(""); else -> use(folders[i]) }
        }
        if (account.provider != Account.REMOTE_AGENT) choose(local.projects().map { "/workspace/$it" })
        else work("Loading projects", account) { agent, cancel -> val found = agent.projects(account, cancel); main.ui { choose(found) }; "${found.size} projects" }
    }

    private fun changes(account: Account): Unit = work("Loading changed files", account) { agent, cancel ->
        val changes = agent.changes(account, cancel)
        main.ui { if (changes.isNotEmpty()) main.searchList("Changed files", changes.map { "${it.file}, ${it.status}, ${it.additions} added, ${it.deletions} removed" }) { main.readText(changes[it].file, OpenCodeBackend.changeText(changes[it])) } }
        if (changes.isEmpty()) "No uncommitted changes, or this folder does not use Git." else "${changes.size} changed files"
    }

    private fun files(account: Account, path: String): Unit = work("Loading files", account) { agent, cancel ->
        val files = agent.files(account, path, cancel)
        main.ui {
            val up = if (path.isEmpty()) null else "Up" to { files(account, path.replace('\\', '/').substringBeforeLast('/', "")); Unit }
            main.searchList(path.ifEmpty { "Project files" }, files.map { it.path.substringAfterLast('/').substringAfterLast('\\') + if (it.directory) ", folder" else "" }, up) { i ->
                if (files[i].directory) files(account, files[i].path) else read(account, files[i].path)
            }
        }
        "${files.size} items"
    }

    private fun read(account: Account, path: String): Unit = work("Loading file", account) { agent, cancel ->
        val bytes = agent.read(account, path, cancel)
        require(0.toByte() !in bytes.take(8000)) { "This is not a text file." }
        // shortcut: a very long file is cut, because one text view of megabytes stalls screen readers; add paging if needed.
        val text = bytes.toString(Charsets.UTF_8)
        main.ui { main.readText(path, if (text.length <= TEXT_LIMIT) text.ifEmpty { "This file is empty." } else text.take(TEXT_LIMIT) + "\n\nThe file is longer; the first $TEXT_LIMIT characters are shown.") }
        "File opened"
    }

    private fun commands(account: Account): Unit = work("Loading commands", account) { agent, cancel ->
        val commands = agent.commands(account, cancel) + ("compact" to "Summarize the session to free space")
        main.ui { main.searchList("Agent commands", commands.map { "/${it.first}" + if (it.second.isBlank()) "" else ", ${it.second}" }) { main.compose("/${commands[it].first} ") } }
        "${commands.size} commands"
    }

    private fun shell(account: Account) = main.textPrompt("Shell command, runs without asking again", "") { command ->
        val chat = main.conversationId
        work("Running the command. Stop ends the wait, not the command.", account) { agent, cancel ->
            val session = controller.agentSession(chat, account).ifEmpty { agent.newSession(account, cancel).also { if (chat.isNotEmpty() && main.store.messages(chat).isEmpty()) controller.setAgentSession(chat, account, it) } }
            val output = agent.shell(account, session, command, cancel)
            main.ui { main.readText("Command output", output.take(TEXT_LIMIT)) }
            "Command finished"
        }
    }

    private fun agents(account: Account): Unit = work("Loading agents", account) { agent, cancel ->
        val agents = agent.agents(account, cancel)
        main.ui { main.pick("Agent", agents.map { it.first + if (it.second.isBlank()) "" else ", ${it.second}" } + "Server default") { i ->
            val chosen = agents.getOrNull(i)?.first.orEmpty()
            main.store.saveAccount(account.copy(agent = chosen)); main.reloadAccounts(); main.say("Agent set to ${chosen.ifEmpty { "server default" }}")
        } }
        "${agents.size} agents"
    }

    private fun providers(account: Account): Unit = work("Loading model providers", account) { agent, cancel ->
        val providers = agent.providers(account, cancel)
        main.ui { main.searchList("Model providers", providers.map { it.name + if (it.connected) ", connected" else "" }) { i ->
            val provider = providers[i]
            val ways = provider.signIns.map { it.label to { browserSignIn(account, provider, it) } } + if (provider.takesKey) listOf("API key" to { providerKey(account, provider) }) else emptyList()
            if (provider.connected) main.confirm("Disconnect ${provider.name}? Its key is removed from the agent.") { work("Disconnecting", account) { a, c -> a.disconnectProvider(account, provider.id, c); "${provider.name} disconnected" } }
            else if (ways.size == 1) ways[0].second() else main.pick("Connect ${provider.name}", ways.map { it.first }) { ways[it].second() }
        } }
        "${providers.count { it.connected }} of ${providers.size} providers connected"
    }

    private fun providerKey(account: Account, provider: AgentProvider) = keyForm("Connect ${provider.name}") { value ->
        work("Connecting ${provider.name}", account) { a, c -> a.connectProvider(account, provider.id, value, c); "${provider.name} connected. Choose a model with the Model button." }
    }
    private fun keyForm(title: String, use: (String) -> Unit) {
        val key = main.input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        main.form(title, listOf(TextView(main).apply { text = "The key is sent to the agent, which stores it. BlindPilot does not keep a copy." }, main.labeled("API key", key))) {
            val value = key.text.toString().trim()
            if (value.isEmpty()) return@form "Enter the API key."
            use(value)
            null
        }
    }
    private fun browserSignIn(account: Account, provider: AgentProvider, method: AgentSignIn): Unit = work("Signing in to ${provider.name}. Choose Stop to cancel.", account) { agent, cancel ->
        agent.signIn(account, provider.id, method, cancel) { url, instructions -> browse(url, cancel, instructions) }
        "${provider.name} connected. Choose a model with the Model button."
    }
    /** Opens a sign-in page and waits until the user comes back, so nothing opens on top of it. Instructions such as a code to enter stay readable here. */
    private fun browse(url: String, cancel: Cancellation, instructions: String = "") {
        require(url.startsWith("https://")) { "The sign-in page is not secure." }
        main.ui {
            if (instructions.isNotBlank()) { main.readText("Sign-in", "$instructions\n\nThe page is $url"); main.say(instructions) }
            openPage(url)
        }
        val opened = System.nanoTime() + 5_000_000_000
        while (controller.foreground && System.nanoTime() < opened) { cancel.check(); Thread.sleep(100) }
        while (!controller.foreground) { cancel.check(); Thread.sleep(200) }
    }
    private fun openPage(url: String) = try { main.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: android.content.ActivityNotFoundException) { main.say("No browser is installed.") }

    private fun signIn(account: Account) {
        val claude = account.provider == Account.CLAUDE_AGENT
        if (claude) main.task("Signing in to Claude. Choose Stop to cancel.") { cancel -> controller.kept(cancel) {
            controller.claude(cancel).signIn(cancel, { browse(it, cancel) }) { controller.ask("Sign in on the page that opened. Then paste the code it shows here.", emptyList(), false, cancel) }
            "Signed in to Claude"
        } } else {
            fun start(key: String) = main.task("Signing in to Codex. Choose Stop to cancel.") { cancel -> controller.kept(cancel) { controller.codex(cancel).signIn(key, cancel) { browse(it, cancel) }; "Signed in to Codex" } }
            main.pick("Sign in to Codex", listOf("ChatGPT account, in the browser", "OpenAI API key")) { if (it == 0) start("") else keyForm("OpenAI API key", ::start) }
        }
    }
    private fun signOut(account: Account) = main.confirm("Sign out of ${account.name} on this device?") {
        main.task("Signing out") { cancel -> if (account.provider == Account.CLAUDE_AGENT) controller.claude(cancel).signOut() else controller.codex(cancel).signOut(cancel); "Signed out" }
    }

    private fun preview(account: Account) = main.textPrompt("Port of the web page, for example 3000", "") { value ->
        val port = value.toIntOrNull()?.takeIf { it in 1..65535 }
        requireNotNull(port) { "Enter a port number from 1 to 65535." }
        val host = if (account.provider == Account.REMOTE_AGENT) requireNotNull(Uri.parse(account.baseUrl).host) { "This account has no address." } else "127.0.0.1"
        openPage("http://$host:$port/")
    }

    private fun mcp(account: Account): Unit = work("Loading MCP servers", account) { agent, cancel ->
        val servers = agent.mcpServers(account, cancel)
        main.ui { main.pick("MCP servers", servers.map { "${it.name}, ${it.status.replace('_', ' ')}" + if (it.error.isBlank()) "" else ": ${it.error.take(200)}" } + "Add server until the agent restarts") { i ->
            if (i == servers.size) {
                val name = main.input(""); val address = main.input("https://", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
                main.form("Add MCP server", listOf(main.labeled("Name", name), main.labeled("Address", address))) {
                    val n = name.text.toString().trim(); val a = address.text.toString().trim()
                    if (n.isEmpty() || Uri.parse(a).host.isNullOrEmpty()) return@form "Enter a name and a full address."
                    work("Adding $n", account) { agent2, c -> agent2.addMcp(account, n, a, c); "$n added" }
                    null
                }
            } else {
                val on = servers[i].status != "connected"
                work(if (on) "Connecting ${servers[i].name}" else "Disconnecting ${servers[i].name}", account) { a, c -> a.switchMcp(account, servers[i].name, on, c)
                    a.mcpServers(account, c).find { it.name == servers[i].name }.let { "${servers[i].name}: ${it?.status?.replace('_', ' ')} ${it?.error.orEmpty()}".trim() } }
            }
        } }
        "${servers.size} MCP servers"
    }

    // On this device

    private fun device() {
        if (!local.installed) return main.confirm("Set up OpenCode on this device? It downloads about 150 MB and uses about 400 MB: Alpine Linux and OpenCode, checked against their published checksums, and Linux packages such as Git. " +
            "The agent runs with BlindPilot's own permissions, so it could read BlindPilot's saved data. It asks before it runs commands or changes files; read each request.") { setUp() }
        val actions = listOf<Pair<String, () -> Unit>>(
            "Use this agent" to { use() },
            "Projects" to ::projects,
            "Update OpenCode and Linux packages" to { setUp() },
            "Claude Code, ${local.version(AgentTool.CLAUDE).ifEmpty { "not installed" }}" to { tool(AgentTool.CLAUDE) },
            "Codex, ${local.version(AgentTool.CODEX).ifEmpty { "not installed" }}" to { tool(AgentTool.CODEX) },
            "Stop the server" to { main.task("Stopping the agent's server") { local.stop(); "Agent server stopped" } },
            "Delete the agent and all its projects" to { main.confirm("Delete OpenCode, Claude Code, Codex, their sign-ins, their sessions, and every project in its workspace from this device? This cannot be undone. Export projects you want to keep first.") {
                if (controller.busy) main.say("Stop running tasks first.") else main.task("Deleting the on-device agent") { local.remove(); "On-device agent deleted" }
            } },
        )
        main.pick("On-device agent, OpenCode ${local.version()}, ${if (local.running) "running" else "stopped"}", actions.map { it.first }) { actions[it].second() }
    }

    private fun tool(tool: AgentTool) {
        if (!local.installed(tool)) return main.confirm("Install ${tool.title} on this device? It downloads ${tool.size}. It needs an account or API key of its own.") { setUp(tool) }
        main.pick("${tool.title} ${local.version(tool)}", listOf("Use this agent", "Update", "Remove")) { when (it) {
            0 -> use(tool)
            1 -> setUp(tool)
            else -> main.confirm("Remove ${tool.title} from this device? Your projects and its sign-in stay.") { if (controller.busy) main.say("Stop running tasks first.") else main.task("Removing ${tool.title}") { local.remove(tool); "${tool.title} removed" } }
        } }
    }

    private fun setUp(tool: AgentTool = AgentTool.OPENCODE) {
        if (controller.runningChats().isNotEmpty()) return main.say("Wait for the running chats to finish first.")
        main.task("Setting up the on-device agent. Choose Stop to cancel.") { cancel ->
            val version = controller.kept(cancel) { local.setUp(cancel, tool, main::say, main.progress("Downloading")) }
            main.ui { use(tool) }
            if (tool == AgentTool.OPENCODE) "OpenCode $version is ready on this device. Next, choose Coding agent, Model providers to connect one, or the Model button to pick a model."
            else "${tool.title} $version is ready on this device. Next, choose Coding agent, Sign in."
        }
    }

    private fun use(tool: AgentTool = AgentTool.OPENCODE) {
        val account = main.store.accounts().find { it.provider == tool.account } ?: Account(name = if (tool == AgentTool.OPENCODE) "On-device agent" else tool.title, provider = tool.account).also(main.store::saveAccount)
        main.useAccount(account)
    }

    private fun projects() {
        val projects = local.projects()
        main.pick("Projects on this device", projects + "New project" + "Import project from ZIP") { i ->
            when (i) {
                projects.size -> main.textPrompt("Project name", "") { main.say("Project ${local.newProject(it).name} created") }
                projects.size + 1 -> main.pickProjectArchive()
                else -> main.pick(projects[i], listOf("Use for new chats", "Export as ZIP", "Delete")) { action ->
                    when (action) {
                        0 -> { if (account()?.takeIf { it.provider != Account.REMOTE_AGENT } == null) use(); account()?.let { main.store.saveAccount(it.copy(directory = "/workspace/${projects[i]}")); main.reloadAccounts(); main.say("New chats work in ${projects[i]}") } }
                        1 -> main.saveProjectArchive(projects[i])
                        else -> main.confirm("Delete the project ${projects[i]} and all its files? This cannot be undone.") { main.task("Deleting ${projects[i]}") { local.deleteProject(projects[i]); "${projects[i]} deleted" } }
                    }
                }
            }
        }
    }

    private companion object { const val TEXT_LIMIT = 100_000 }
}
