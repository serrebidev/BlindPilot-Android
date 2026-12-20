package org.blindpilot.android.data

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
        assertEquals(65L, usage.completionTokens)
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
        assertTrue(store.groupsByConversation().isEmpty())
        store.addConversationGroup("c", "Kept group")
        assertEquals(mapOf("c" to listOf("Kept group")), store.groupsByConversation())
        store.savePrompt("new", "n")
        assertEquals("new", store.prompts().last().first)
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
