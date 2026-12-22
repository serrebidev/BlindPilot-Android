package org.blindpilot.android.data

import android.content.ContentValues
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.blindpilot.android.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoreTest {
    private fun store(): Store {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("blindpilot.db")
        return Store(context, MemorySecrets())
    }
    @Test fun chatOverridesNeverAlterTheProfileOrAnotherChat() {
        store().use { db ->
            val profile = Profile(name = "Shared")
            db.saveProfile(profile)
            val a = db.newConversation("A", "acct", profile.id)
            val b = db.newConversation("B", "acct", profile.id)
            val custom = profile.copy(model = "test", temperature = 0.2, systemPrompt = "Short")
            db.setChatProfile(a, custom)
            assertEquals(custom, db.chatProfile(a))
            assertNull(db.chatProfile(b))
            assertEquals(profile, db.profiles().single())
            db.setChatProfile(a, null)
            assertNull(db.chatProfile(a))
        }
    }

    @Test fun responseDetailsAndDeletionStayWithTheirMessage() {
        store().use { db ->
            val a = db.newConversation("A", "acct", "p")
            val b = db.newConversation("B", "acct", "p")
            val first = db.addMessage(a, ChatMessage("user", "keep"))
            val reply = db.addMessage(a, ChatMessage("assistant", "answer"))
            db.recordResponse(reply, "test-model", TurnUsage(totalTokens = 37))
            assertEquals("Model: test-model\nTotal tokens: 37", db.responseDetails(reply))
            db.addMessage(b, ChatMessage("user", "other chat"))
            db.addMessage(a, ChatMessage("user", "last"))
            assertEquals(0, db.deleteFrom(b, reply))
            assertEquals(2, db.deleteFrom(a, reply))
            assertEquals("", db.responseDetails(reply))
            assertEquals(first, db.rows(a).single().id)
            assertEquals("other chat", db.rows(b).single().message.content)
        }
    }

    @Test fun accountSecretsAreSeparateAndRoundTrip() {
        val store = store()
        val account = Account(name="Test", apiKey="private-key", credential="private-refresh")
        store.saveAccount(account)
        assertEquals(account, store.accounts().single())
        val cursor = store.readableDatabase.rawQuery("SELECT payload FROM accounts", null)
        cursor.use { it.moveToFirst(); assertFalse(it.getString(0).contains("private-key")); assertFalse(it.getString(0).contains("private-refresh")) }
        store.close()
    }
    @Test fun interruptedGenerationPreservesHistoryAndDraft() {
        val store = store()
        val id = store.newConversation("Test", "account", "profile")
        store.setDraft(id, "unsent")
        store.addMessage(id, ChatMessage("user", "hello"))
        val message = store.addMessage(id, ChatMessage("assistant", "partial"), "streaming")
        store.recoverInterrupted()
        assertEquals("partial", store.messages(id).last().content)
        assertEquals("interrupted", store.messageState(message))
        assertEquals("unsent", store.conversation(id)!!.draft)
        store.close()
    }
    @Test fun deleteConversationDoesNotDeleteAnotherConversation() {
        val store = store()
        val first = store.newConversation("First", "a", "p")
        val second = store.newConversation("Second", "a", "p")
        store.addMessage(first, ChatMessage("user", "one"))
        store.addMessage(second, ChatMessage("user", "two"))
        store.deleteConversation(first)
        assertEquals(listOf("two"), store.messages(second).map { it.content })
        assertTrue(store.messages(first).isEmpty())
        store.close()
    }
    @Test fun conversationUsageAccumulatesReportedFieldsOnly() {
        val store = store()
        val id = store.newConversation("Usage", "a", "p")
        assertNull("Nothing reported yet reads as unknown, not zero", store.usageFor(id))
        store.addUsage(id, TurnUsage(promptTokens = 100, completionTokens = 40, totalTokens = 140, cost = 0.10))
        store.addUsage(id, TurnUsage(promptTokens = 50, completionTokens = 10, totalTokens = 60))
        store.addUsage(id, TurnUsage(completionTokens = 5))
        val usage = store.usageFor(id)!!
        assertEquals(150L, usage.promptTokens)
        assertEquals(55L, usage.completionTokens)
        assertEquals(200L, usage.totalTokens)
        assertEquals(0.10, usage.cost!!, 1e-9)
        assertEquals(3, usage.turns)
        assertEquals("Cost covers one of three turns", 1, usage.costTurns)
        assertTrue(usage.costPartial)
        store.close()
    }
    @Test fun deleteConversationDeletesItsUsage() {
        val store = store()
        val first = store.newConversation("First", "a", "p")
        val second = store.newConversation("Second", "a", "p")
        store.addUsage(first, TurnUsage(totalTokens = 10))
        store.addUsage(second, TurnUsage(totalTokens = 20))
        store.deleteConversation(first)
        assertNull(store.usageFor(first))
        assertEquals(20L, store.usageFor(second)!!.totalTokens)
        store.close()
    }
    @Test fun promptsKeepTheirOrderAndMove() {
        val store = store()
        store.savePrompt("b", "2"); store.savePrompt("a", "1"); store.savePrompt("c", "3")
        assertEquals(listOf("b", "a", "c"), store.prompts().map { it.first })
        assertTrue(store.movePrompt("c", -1))
        assertEquals(listOf("b", "c", "a"), store.prompts().map { it.first })
        assertFalse(store.movePrompt("b", -1))
        assertFalse(store.movePrompt("a", 1))
        store.close()
    }
    @Test fun conversationGroupsKeepMultipleMembershipsAndRemoveEmptyGroups() {
        val store = store()
        val first = store.newConversation("First", "a", "p")
        val second = store.newConversation("Second", "a", "p")
        store.addConversationGroup(first, "Work")
        store.addConversationGroup(first, "Drafts")
        store.addConversationGroup(second, "work")
        store.addConversationGroup(second, "Work")
        assertEquals(listOf("Drafts", "Work"), store.groupsByConversation()[first])
        assertEquals(listOf("Work"), store.groupsByConversation()[second])
        store.removeConversationGroup(first, "Drafts")
        store.deleteConversation(second)
        assertEquals(mapOf(first to listOf("Work")), store.groupsByConversation())
        store.close()
    }
    @Test fun versionOneDatabaseUpgradesWithPromptsAlphabetical() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("blindpilot.db")
        context.openOrCreateDatabase("blindpilot.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT NOT NULL,account_id TEXT NOT NULL,profile_id TEXT NOT NULL,updated INTEGER NOT NULL,draft TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,conversation_id TEXT NOT NULL,role TEXT NOT NULL,content TEXT NOT NULL,attachments TEXT NOT NULL,state TEXT NOT NULL)")
            db.execSQL("CREATE TABLE prompts(id TEXT PRIMARY KEY,title TEXT NOT NULL,body TEXT NOT NULL)")
            db.execSQL("INSERT INTO prompts VALUES('1','zeta','z'),('2','alpha','a'),('3','mid','m')")
            db.execSQL("INSERT INTO conversations VALUES('c','Kept','a','p',1,'draft')")
            db.version = 1
        }
        val store = Store(context, MemorySecrets())
        assertEquals(listOf("alpha" to "a", "mid" to "m", "zeta" to "z"), store.prompts())
        assertEquals("draft", store.conversation("c")!!.draft)
        assertFalse(store.conversation("c")!!.pinned)
        assertTrue(store.groupsByConversation().isEmpty())
        store.addConversationGroup("c", "Kept group")
        assertEquals(mapOf("c" to listOf("Kept group")), store.groupsByConversation())
        store.savePrompt("new", "n")
        assertEquals("new", store.prompts().last().first)
        store.close()
    }
    @Test fun pinnedConversationsSortFirstThenByUpdatedAndUnpinRestoresOrder() {
        val store = store()
        val first = store.newConversation("First", "a", "p")
        val second = store.newConversation("Second", "a", "p")
        store.writableDatabase.update("conversations", ContentValues().apply { put("updated", 100L) }, "id=?", arrayOf(first))
        store.writableDatabase.update("conversations", ContentValues().apply { put("updated", 200L) }, "id=?", arrayOf(second))
        assertEquals(listOf(second, first), store.conversations().map { it.id })
        assertTrue(store.conversations().none { it.pinned })
        store.setPinned(first, true)
        assertTrue(store.conversation(first)!!.pinned)
        assertFalse(store.conversation(second)!!.pinned)
        assertEquals(listOf(first, second), store.conversations().map { it.id })
        // Pinning does not change updated, so two pinned conversations keep newest-first order.
        assertEquals(100L, store.conversation(first)!!.updated)
        store.setPinned(second, true)
        assertEquals(listOf(second, first), store.conversations().map { it.id })
        store.setPinned(first, false)
        assertFalse(store.conversation(first)!!.pinned)
        assertEquals(listOf(second, first), store.conversations().map { it.id })
        store.setPinned(second, false)
        assertEquals(listOf(second, first), store.conversations().map { it.id })
        store.close()
    }
    @Test fun versionThreeDatabaseUpgradesToVersionFourWithPinnedColumn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("blindpilot.db")
        context.openOrCreateDatabase("blindpilot.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT NOT NULL,account_id TEXT NOT NULL,profile_id TEXT NOT NULL,updated INTEGER NOT NULL,draft TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,conversation_id TEXT NOT NULL,role TEXT NOT NULL,content TEXT NOT NULL,attachments TEXT NOT NULL,state TEXT NOT NULL)")
            db.execSQL("CREATE INDEX messages_conversation ON messages(conversation_id,id)")
            db.execSQL("CREATE TABLE prompts(id TEXT PRIMARY KEY,title TEXT NOT NULL,body TEXT NOT NULL,position INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE conversation_groups(conversation_id TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, PRIMARY KEY(conversation_id, name))")
            db.execSQL("CREATE INDEX conversation_groups_name ON conversation_groups(name)")
            db.execSQL("INSERT INTO conversations VALUES('older','Older','a','p',100,'')")
            db.execSQL("INSERT INTO conversations VALUES('newer','Newer','a','p',200,'kept draft')")
            db.version = 3
        }
        val store = Store(context, MemorySecrets())
        // The v3 database now upgrades through v4 (pinned) all the way to v5 (archived).
        assertEquals(6, store.readableDatabase.version)
        val columns = store.readableDatabase.rawQuery("PRAGMA table_info(conversations)", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(1)) }
        }
        assertTrue("pinned" in columns)
        assertTrue("archived" in columns)
        assertEquals(listOf("newer", "older"), store.conversations().map { it.id })
        assertTrue(store.conversations().none { it.pinned })
        assertEquals("kept draft", store.conversation("newer")!!.draft)
        store.setPinned("older", true)
        assertTrue(store.conversation("older")!!.pinned)
        assertEquals(listOf("older", "newer"), store.conversations().map { it.id })
        store.close()
    }
    @Test fun versionFourDatabaseUpgradesToVersionFiveWithArchivedColumn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("blindpilot.db")
        context.openOrCreateDatabase("blindpilot.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT NOT NULL,account_id TEXT NOT NULL,profile_id TEXT NOT NULL,updated INTEGER NOT NULL,draft TEXT NOT NULL DEFAULT '',pinned INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,conversation_id TEXT NOT NULL,role TEXT NOT NULL,content TEXT NOT NULL,attachments TEXT NOT NULL,state TEXT NOT NULL)")
            db.execSQL("CREATE INDEX messages_conversation ON messages(conversation_id,id)")
            db.execSQL("CREATE TABLE prompts(id TEXT PRIMARY KEY,title TEXT NOT NULL,body TEXT NOT NULL,position INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE conversation_groups(conversation_id TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, PRIMARY KEY(conversation_id, name))")
            db.execSQL("CREATE INDEX conversation_groups_name ON conversation_groups(name)")
            db.execSQL("INSERT INTO conversations VALUES('older','Older','a','p',100,'',0)")
            db.execSQL("INSERT INTO conversations VALUES('newer','Newer','a','p',200,'kept draft',1)")
            db.version = 4
        }
        val store = Store(context, MemorySecrets())
        assertEquals(6, store.readableDatabase.version)
        val columns = store.readableDatabase.rawQuery("PRAGMA table_info(conversations)", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(1)) }
        }
        assertTrue("archived" in columns)
        assertTrue(store.conversations().none { it.archived })
        assertTrue(store.archivedConversations().isEmpty())
        // Existing rows survive unarchived, pinned first as before.
        assertEquals(listOf("newer", "older"), store.conversations().map { it.id })
        assertEquals("kept draft", store.conversation("newer")!!.draft)
        store.setArchived("older", true)
        assertTrue(store.conversation("older")!!.archived)
        assertEquals(listOf("newer"), store.conversations().map { it.id })
        assertEquals(listOf("older"), store.archivedConversations().map { it.id })
        store.close()
    }
    @Test fun archivedConversationsLeaveTheMainListAndRestoreReturnsThem() {
        val store = store()
        val first = store.newConversation("First", "a", "p")
        val second = store.newConversation("Second", "a", "p")
        val third = store.newConversation("Third", "a", "p")
        store.addMessage(first, ChatMessage("user", "needle one"))
        store.addMessage(second, ChatMessage("user", "needle two"))
        store.writableDatabase.update("conversations", ContentValues().apply { put("updated", 100L) }, "id=?", arrayOf(first))
        store.writableDatabase.update("conversations", ContentValues().apply { put("updated", 300L) }, "id=?", arrayOf(second))
        store.writableDatabase.update("conversations", ContentValues().apply { put("updated", 200L) }, "id=?", arrayOf(third))
        store.setArchived(first, true)
        store.setArchived(second, true)
        // Main list and its search exclude archived conversations, by title and by message text.
        assertEquals(listOf(third), store.conversations().map { it.id })
        assertTrue(store.conversations("First").isEmpty())
        assertTrue(store.conversations("needle").isEmpty())
        // The archived list is where they are found, newest first, by title and by message text.
        assertEquals(listOf(second, first), store.archivedConversations().map { it.id })
        assertEquals(listOf(first), store.archivedConversations("First").map { it.id })
        assertEquals(listOf(second, first), store.archivedConversations("needle").map { it.id })
        assertTrue(store.archivedConversations().all { it.archived })
        // Archiving changed neither the updated time nor the messages, and lookup by id still works.
        assertEquals(100L, store.conversation(first)!!.updated)
        assertEquals(listOf("needle one"), store.messages(first).map { it.content })
        // Restore returns the conversation to the main list in its old position.
        store.setArchived(first, false)
        assertFalse(store.conversation(first)!!.archived)
        assertEquals(listOf(third, first), store.conversations().map { it.id })
        assertEquals(listOf(second), store.archivedConversations().map { it.id })
        store.close()
    }
    @Test fun autoArchiveRuleHonoursModeAndExemptsOpenRunningAndPinned() {
        val store = store()
        val now = 100L * 24 * 60 * 60 * 1000
        val day = 24L * 60 * 60 * 1000
        fun aged(title: String, updated: Long, pinned: Boolean = false): String {
            val id = store.newConversation(title, "a", "p")
            store.writableDatabase.update("conversations", ContentValues().apply { put("updated", updated) }, "id=?", arrayOf(id))
            if (pinned) store.setPinned(id, true)
            return id
        }
        val stale = aged("Stale", now - 90 * day)
        val fresh = aged("Fresh", now - day)
        val stalePinned = aged("Stale pinned", now - 90 * day, pinned = true)
        val staleOpen = aged("Stale open", now - 90 * day)
        val staleRunning = aged("Stale running", now - 90 * day)
        val exempt = setOf(staleOpen, staleRunning)
        val all = store.conversations()
        // Off by default: nothing is picked, however old everything is.
        assertTrue(AutoArchiver.select(all, AutoArchiveMode.OFF, 30, exempt, now).isEmpty())
        assertTrue(AutoArchiver.select(all, AutoArchiveMode.DAYS, 0, exempt, now).isEmpty())
        // Days rule: only the stale conversation that is neither pinned nor open nor running.
        assertEquals(listOf(stale), AutoArchiver.select(all, AutoArchiveMode.DAYS, 30, exempt, now).map { it.id })
        // Applying the pass archives only that one, and deletes nothing.
        AutoArchiver.select(all, AutoArchiveMode.DAYS, 30, exempt, now).forEach { store.setArchived(it.id, true) }
        assertEquals(listOf(stale), store.archivedConversations().map { it.id })
        assertEquals(setOf(fresh, stalePinned, staleOpen, staleRunning), store.conversations().map { it.id }.toSet())
        store.close()
    }
    @Test fun autoArchiveMaxRuleArchivesOldestAndPinnedStillCountsTowardTheCap() {
        val store = store()
        fun aged(title: String, updated: Long, pinned: Boolean = false): String {
            val id = store.newConversation(title, "a", "p")
            store.writableDatabase.update("conversations", ContentValues().apply { put("updated", updated) }, "id=?", arrayOf(id))
            if (pinned) store.setPinned(id, true)
            return id
        }
        val newest = aged("Newest", 300L)
        val middle = aged("Middle", 200L)
        val oldest = aged("Oldest", 100L)
        // Keep at most 2 of 3: only the oldest goes.
        assertEquals(listOf(oldest), AutoArchiver.select(store.conversations(), AutoArchiveMode.MAX, 2, emptySet(), 400L).map { it.id })
        // A pinned conversation is never picked, but it occupies one of the 2 slots, so with it
        // present only one of the other two may stay and the older of them goes too.
        val pinned = aged("Pinned", 400L, pinned = true)
        val picked = AutoArchiver.select(store.conversations(), AutoArchiveMode.MAX, 2, emptySet(), 500L).map { it.id }
        assertEquals(listOf(middle, oldest), picked)
        assertFalse(pinned in picked)
        assertFalse(newest in picked)
        store.close()
    }
    @Test fun updatePromptRenamesAndEditsBody() {
        val store = store()
        store.savePrompt("Old title", "old body")
        store.updatePrompt("Old title", "New title", "new body")
        assertEquals(listOf("New title" to "new body"), store.prompts())
        store.close()
    }
    @Test fun regenerateTrimsOnlyLaterMessagesInThatConversation() {
        val store = store()
        val chat = store.newConversation("Chat", "a", "p")
        val other = store.newConversation("Other", "a", "p")
        val question = store.addMessage(chat, ChatMessage("user", "q1"))
        store.addMessage(chat, ChatMessage("assistant", "a1"))
        store.addMessage(chat, ChatMessage("user", "q2"))
        store.addMessage(other, ChatMessage("user", "keep"))
        store.deleteMessagesAfter(chat, question)
        assertEquals(listOf(question), store.rows(chat).map { it.id })
        assertEquals(listOf("keep"), store.messages(other).map { it.content })
        store.close()
    }
}

private class MemorySecrets : Secrets {
    private val data = mutableMapOf<String,String>()
    override fun put(id:String,value:String) { data[id]=value }
    override fun get(id:String):String = data[id].orEmpty()
    override fun remove(id:String) { data.remove(id) }
}
