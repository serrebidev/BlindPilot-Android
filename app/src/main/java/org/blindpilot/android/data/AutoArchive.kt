package org.blindpilot.android.data

import java.util.concurrent.TimeUnit

/** The one auto-archive rule chosen in Preferences. Off is the default. */
enum class AutoArchiveMode { OFF, DAYS, MAX }

/**
 * Picks which active conversations one auto-archive pass archives. Pure, so the rule and its
 * exemptions are testable without a database or a running controller.
 *
 * Pinned conversations and any id in [exempt] (open or currently running chats) are never picked,
 * but for [AutoArchiveMode.MAX] they still count toward the cap, as upstream's SessionAutoArchiver
 * does: the cap is on how many conversations stay active in total, so fewer of the archivable ones
 * are kept to make room. Archiving only ever sets the archived flag; nothing here deletes.
 */
object AutoArchiver {
    fun select(conversations: List<Conversation>, mode: AutoArchiveMode, value: Int, exempt: Set<String>, now: Long): List<Conversation> {
        if (mode == AutoArchiveMode.OFF || value < 1) return emptyList()
        val candidates = conversations.filterNot { it.pinned || it.id in exempt }
        return when (mode) {
            AutoArchiveMode.OFF -> emptyList()
            AutoArchiveMode.DAYS -> {
                val cutoff = now - TimeUnit.DAYS.toMillis(value.toLong())
                candidates.filter { it.updated < cutoff }
            }
            AutoArchiveMode.MAX -> {
                val protectedCount = conversations.size - candidates.size
                val keep = (value - protectedCount).coerceAtLeast(0)
                candidates.sortedByDescending { it.updated }.drop(keep)
            }
        }
    }
}
