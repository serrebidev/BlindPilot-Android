package org.blindpilot.android.core

import java.io.InterruptedIOException
import java.util.UUID

data class Account(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "New account",
    val provider: String = "openai_compatible",
    val baseUrl: String = "",
    val apiKey: String = "",
    val apiMode: String = "chat_completions",
    val model: String = "",
    val username: String = "",
    val credential: String = "token",
    val sessionId: String = "",
    val customHeaders: String = "{}",
    val customBody: String = "{}",
    /** Coding agents only: the project folder on the server; blank uses the server's own. */
    val directory: String = "",
    /** Coding agents only: the agent to use, such as build or plan; blank uses the server's default. */
    val agent: String = "",
    /** Coding agents only: new sessions ask before commands, file changes and other folders. */
    val askFirst: Boolean = true,
    /** Coding agents only: plain HTTP to an address on the user's own network. */
    val allowHttp: Boolean = false,
) {
    val isOpenCode get() = provider == REMOTE_AGENT || provider == LOCAL_AGENT
    val isAgent get() = isOpenCode || provider == CLAUDE_AGENT || provider == CODEX_AGENT
    /** Hermes and coding agents have a default model of their own. */
    val needsModel get() = provider != "hermes" && !isAgent

    companion object {
        const val REMOTE_AGENT = "opencode_agent"
        const val LOCAL_AGENT = "local_agent"
        const val CLAUDE_AGENT = "claude_agent"
        const val CODEX_AGENT = "codex_agent"
    }
}

data class Profile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Default",
    val systemPrompt: String = "You are a helpful assistant. The user is blind; describe useful details in words.",
    val temperature: Double = 0.7,
    val maxTokens: Int = 2048,
    val contextSize: Int = 4096,
    val reasoningEffort: String = "",
    val serverTools: List<String> = emptyList(),
    val streaming: Boolean = true,
    /** Applied when the profile is chosen; blank keeps the current account or model. */
    val accountId: String = "",
    val model: String = "",
)

data class Attachment(val name: String, val mimeType: String, val path: String)
data class ChatMessage(val role: String, val content: String, val attachments: List<Attachment> = emptyList())
data class ChatRequest(val account: Account, val profile: Profile, val messages: List<ChatMessage>, val jsonOutput: Boolean = false,
    /** Coding agents only: watch the work already running in the account's session and send nothing. */
    val follow: Boolean = false)
/** What a [GenerationEvent] describes: a plain status line, or one tool or subagent activity. */
enum class GenerationEventKind { STATUS, TOOL, SUBAGENT }

/** Whether a tool or subagent activity is still running or has finished. */
enum class ActivityState { RUNNING, DONE }

/**
 * One tool or subagent activity of a response, shown as its own row while that response is the
 * chat's latest. Transient like the Thinking text: never saved, replaced by the next turn.
 */
data class ToolActivity(val name: String, val summary: String, val subagent: Boolean = false, val state: ActivityState = ActivityState.RUNNING)

/**
 * What one turn used, as the provider reported it. Every field is nullable: null means the
 * provider did not report that number, never that it was zero. Nothing here is estimated.
 */
data class TurnUsage(
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val totalTokens: Long? = null,
    val cost: Double? = null,
)

/** [later]'s reported fields replace this one's; fields it leaves null keep this one's values. */
fun TurnUsage?.mergedWith(later: TurnUsage?): TurnUsage? {
    if (later == null) return this
    if (this == null) return later
    val prompt = later.promptTokens ?: promptTokens
    val completion = later.completionTokens ?: completionTokens
    // A later partial report (Anthropic's message_delta) replaces a count but carries no total;
    // re-derive the total from the merged counts instead of keeping the earlier partial sum.
    val total = later.totalTokens
        ?: if ((later.promptTokens != null || later.completionTokens != null) && prompt != null && completion != null) prompt + completion
        else totalTokens
    return TurnUsage(promptTokens = prompt, completionTokens = completion, totalTokens = total, cost = later.cost ?: cost)
}

/**
 * Reads a provider `usage` object in any of the shapes the backends speak: chat completions
 * (prompt_tokens, completion_tokens, total_tokens, cost), the Responses API (input_tokens,
 * output_tokens, total_tokens) and Anthropic Messages (input_tokens, output_tokens).
 * Returns null when the object is absent or reports no number at all. A missing total is
 * summed from reported input and output only; that is arithmetic on reported numbers.
 */
fun parseTurnUsage(usage: org.json.JSONObject?): TurnUsage? {
    if (usage == null) return null
    fun count(vararg keys: String): Long? = keys.firstNotNullOfOrNull { (usage.opt(it) as? Number)?.toLong() }
    fun amount(vararg keys: String): Double? = keys.firstNotNullOfOrNull { (usage.opt(it) as? Number)?.toDouble() }
    val prompt = count("prompt_tokens", "input_tokens")
    val completion = count("completion_tokens", "output_tokens")
    val total = count("total_tokens") ?: if (prompt != null && completion != null) prompt + completion else null
    val cost = amount("cost", "total_cost")
    if (prompt == null && completion == null && total == null && cost == null) return null
    return TurnUsage(prompt, completion, total, cost)
}

/**
 * Accumulated [TurnUsage] over every turn of one conversation. A field stays null until some
 * turn reports it, so a sum never invents a number for turns that reported nothing.
 */
data class ConversationUsage(
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val totalTokens: Long? = null,
    val cost: Double? = null,
    /** Turns that reported any usage at all. */
    val turns: Int = 0,
    /** Turns that reported a cost; [cost] is summed over these only. */
    val costTurns: Int = 0,
) {
    /** True when a cost is known but at least one counted turn reported none. */
    val costPartial: Boolean get() = cost != null && costTurns < turns

    fun plus(turn: TurnUsage): ConversationUsage = ConversationUsage(
        promptTokens = turn.promptTokens?.let { (promptTokens ?: 0) + it } ?: promptTokens,
        completionTokens = turn.completionTokens?.let { (completionTokens ?: 0) + it } ?: completionTokens,
        totalTokens = turn.totalTokens?.let { (totalTokens ?: 0) + it } ?: totalTokens,
        cost = turn.cost?.let { (cost ?: 0.0) + it } ?: cost,
        turns = turns + 1,
        costTurns = costTurns + if (turn.cost != null) 1 else 0,
    )
}

data class GenerationEvent(
    val text: String = "",
    val reasoning: String = "",
    val status: String = "",
    /** [GenerationEventKind.STATUS] unless the event is one tool or subagent activity. */
    val kind: GenerationEventKind = GenerationEventKind.STATUS,
    /** Tool or subagent name for TOOL and SUBAGENT events; blank otherwise. */
    val toolName: String = "",
    /** One-line detail for TOOL and SUBAGENT events, read in full when the row is opened. */
    val toolSummary: String = "",
    /** True when a TOOL or SUBAGENT event reports that the activity finished. */
    val toolDone: Boolean = false,
    /** Usage the provider reported for this turn, or null when it reported none. */
    val usage: TurnUsage? = null,
)

class Cancellation {
    @Volatile var cancelled: Boolean = false
        private set
    private val handlers = mutableListOf<() -> Unit>()
    fun cancel() {
        val callbacks = synchronized(this) { if (cancelled) return; cancelled = true; handlers.toList().also { handlers.clear() } }
        callbacks.forEach { runCatching { it() } }
    }
    fun onCancel(handler: () -> Unit) {
        val invoke = synchronized(this) { if (cancelled) true else { handlers.add(handler); false } }
        if (invoke) handler()
    }
    fun check() { if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("Stopped") }
}

interface ChatBackend {
    fun generate(request: ChatRequest, cancellation: Cancellation, onEvent: (GenerationEvent) -> Unit): String
    fun models(account: Account, cancellation: Cancellation): List<String>
}
