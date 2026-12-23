package org.blindpilot.android.schedule

import android.content.Context
import org.blindpilot.android.ChatController
import org.blindpilot.android.core.Cancellation
import org.blindpilot.android.core.ChatMessage
import org.blindpilot.android.core.ChatRequest
import org.blindpilot.android.core.Profile
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs one schedule once, synchronously. Call only on a background thread:
 * generation blocks until the backend answers.
 *
 * Safety policy for scheduled runs, by design:
 * - Plain prompt-to-answer generation only. Nothing is auto-accepted, ever.
 * - No device actions: the device-action loop is never entered, so no action
 *   can be proposed, let alone approved, while the user is away.
 * - No Hermes accounts: a Hermes session can demand a live approval or an
 *   answer to a question, and ChatController.ask() denies approvals on
 *   timeout; a scheduled run must never depend on, or answer, either.
 *   Samsung accounts are likewise refused (their backend is not available).
 * - Tools are disabled for the run: the profile is copied with no server
 *   tools and no streaming, and the account's custom request body is cleared,
 *   exactly as MainActivity's compact() and askAside() do for their
 *   unattended generations.
 *
 * The reply is stored as a normal conversation in the main store, the run is
 * recorded in [ScheduleStore], and completion is announced only through
 * ChatController's existing finished-task notification. Streamed tokens are
 * never announced.
 */
object ScheduleRunner {
    /** Runs live in this process right now; stale-run reconciliation spares these. */
    private val liveRunIds = ConcurrentHashMap.newKeySet<String>()

    fun liveRunIds(): Set<String> = liveRunIds.toSet()

    /** Runs [scheduleId] once now and returns the recorded run, or null when the schedule is gone. */
    fun runNow(context: Context, scheduleId: String, automatic: Boolean): ScheduleRun? {
        val appContext = context.applicationContext
        val controller = ChatController.get(appContext)
        val mainStore = controller.store
        val store = ScheduleStore(appContext)
        try {
            store.reconcileStaleRuns(keepIds = liveRunIds())
            val schedule = store.schedule(scheduleId) ?: return null
            if (!schedule.enabled && automatic) {
                return store.recordRunSkipped(scheduleId, "Schedule is disabled.")
            }
            if (store.hasActiveRun(scheduleId)) {
                return store.recordRunSkipped(scheduleId, "The previous run of this schedule is still running.")
            }
            val account = mainStore.accounts().find { it.id == schedule.accountId }
                ?: return failedBeforeConversation(store, scheduleId, "The account for this schedule no longer exists.")
            if (account.provider == "hermes") {
                return failedBeforeConversation(
                    store, scheduleId,
                    "Scheduled prompts cannot run on a Hermes account: Hermes can ask a question or need an approval, and nobody is there to answer. Choose a cloud or on-device account.",
                )
            }
            if (account.isAgent) return failedBeforeConversation(store, scheduleId, "Scheduled prompts cannot run on a coding agent: it asks before it changes files or runs commands, and nobody is there to answer.")
            if (account.provider == "samsung") {
                return failedBeforeConversation(store, scheduleId, "Scheduled prompts cannot run on a Samsung account: that backend is not available yet.")
            }
            if (account.provider != "local" && account.model.isBlank()) {
                return failedBeforeConversation(store, scheduleId, "No model is chosen for this schedule's account. Open the account in BlindPilot and choose a model.")
            }
            val profile = mainStore.profiles().find { it.id == schedule.profileId } ?: mainStore.profiles().firstOrNull() ?: Profile()
            // Safe defaults for an unattended run: no server tools, no streaming, no custom body.
            val safeProfile = profile.copy(serverTools = emptyList(), streaming = false)
            val safeAccount = account.copy(customBody = "{}")
            val conversationId = mainStore.newConversation("Scheduled: ${schedule.displayName}".take(80), account.id, profile.id)
            val run = store.recordRunStarted(scheduleId, conversationId)
            liveRunIds.add(run.id)
            try {
                mainStore.addMessage(conversationId, ChatMessage("user", schedule.prompt))
                val cancel = Cancellation()
                val result = controller.backend(safeAccount, cancel)
                    .generate(controller.withSharedInstructions(ChatRequest(safeAccount, safeProfile, listOf(ChatMessage("user", schedule.prompt)))), cancel) {}
                    .trim()
                check(result.isNotEmpty()) { "The answer came back empty." }
                mainStore.addMessage(conversationId, ChatMessage("assistant", result))
                store.finishRun(run.id, ScheduleRunStatus.COMPLETED, conversationId)
                controller.notifyFinished(conversationId, true, "Scheduled prompt complete: ${schedule.displayName}")
            } catch (e: Exception) {
                val message = ChatController.safeError(e)
                runCatching { mainStore.addMessage(conversationId, ChatMessage("assistant", "Error: $message"), "error") }
                store.finishRun(run.id, ScheduleRunStatus.FAILED, conversationId, message)
                controller.notifyFinished(conversationId, false, "Scheduled prompt failed: ${schedule.displayName}. $message")
            } finally {
                liveRunIds.remove(run.id)
            }
            // A one-time schedule has fired: switch it off so it cannot fire again.
            if (schedule.oneTimeAt != null && schedule.enabled) store.setEnabled(scheduleId, false)
            store.schedule(scheduleId)?.let { ScheduleAlarms.reschedule(appContext, store, it) }
            return store.runs(scheduleId).firstOrNull { it.id == run.id }
        } finally {
            store.close()
        }
    }

    /** Records a failed run for a problem found before any conversation could be created. */
    private fun failedBeforeConversation(store: ScheduleStore, scheduleId: String, reason: String): ScheduleRun {
        val run = store.recordRunStarted(scheduleId)
        store.finishRun(run.id, ScheduleRunStatus.FAILED, error = reason)
        if (store.schedule(scheduleId)?.oneTimeAt != null) store.setEnabled(scheduleId, false)
        return store.runs(scheduleId).firstOrNull { it.id == run.id } ?: run
    }
}
