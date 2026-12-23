package org.blindpilot.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.blindpilot.android.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface Secrets { fun put(id:String,value:String); fun get(id:String):String; fun remove(id:String) }

class KeystoreSecrets(context: Context) : Secrets {
    private val preferences = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("blindpilot", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("blindpilot", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized override fun put(id:String,value:String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(cipher.iv + ciphertext, Base64.NO_WRAP)
        check(preferences.edit().putString(id,encoded).commit()) { "Could not save credentials" }
    }
    @Synchronized override fun get(id:String):String {
        val encoded = preferences.getString(id,null) ?: return ""
        val bytes = Base64.decode(encoded,Base64.NO_WRAP)
        require(bytes.size >= 28) { "Stored credential is damaged. Sign in again." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        return String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8)
    }
    @Synchronized override fun remove(id:String) { check(preferences.edit().remove(id).commit()) }
}

data class MessageRow(val id:Long,val message:ChatMessage,val state:String)
data class Conversation(val id:String,val title:String,val accountId:String,val profileId:String,val updated:Long,val draft:String,val pinned:Boolean=false,val archived:Boolean=false)

class Store(context:Context, private val secrets:Secrets = KeystoreSecrets(context)) : SQLiteOpenHelper(context,"blindpilot.db",null,6) {
    private val files = context.filesDir
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE conversations(id TEXT PRIMARY KEY,title TEXT NOT NULL,account_id TEXT NOT NULL,profile_id TEXT NOT NULL,updated INTEGER NOT NULL,draft TEXT NOT NULL DEFAULT '',pinned INTEGER NOT NULL DEFAULT 0,archived INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT,conversation_id TEXT NOT NULL,role TEXT NOT NULL,content TEXT NOT NULL,attachments TEXT NOT NULL,state TEXT NOT NULL)")
        db.execSQL("CREATE INDEX messages_conversation ON messages(conversation_id,id)")
        db.execSQL("CREATE TABLE prompts(id TEXT PRIMARY KEY,title TEXT NOT NULL,body TEXT NOT NULL,position INTEGER NOT NULL DEFAULT 0)")
        createResponseDetails(db)
        createConversationGroups(db)
        createConversationUsage(db)
    }
    // Runs inside SQLiteOpenHelper's transaction, so a failed step leaves version 1 intact.
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        if (oldVersion < 6) createResponseDetails(db)
        if(oldVersion<2) {
            // Version 2: prompts keep the order you give them; existing ones start alphabetical, as they were shown.
            db.execSQL("ALTER TABLE prompts ADD COLUMN position INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE prompts SET position=(SELECT COUNT(*) FROM prompts p WHERE p.title<prompts.title OR (p.title=prompts.title AND p.rowid<prompts.rowid))")
        }
        if (oldVersion < 3) createConversationGroups(db)
        if (oldVersion < 4) {
            // Version 4: conversations can be pinned; existing ones start unpinned.
            db.execSQL("ALTER TABLE conversations ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 5) {
            // Version 5: conversations can be archived; existing ones start unarchived.
            db.execSQL("ALTER TABLE conversations ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
        }
        createConversationUsage(db)
    }
    /**
     * Per-conversation usage totals. Deliberately not a schema version bump: this slice shares
     * the v3 database with sibling slices that own v4 and v5, so the table is created with
     * IF NOT EXISTS here and lazily on first use ([ensureConversationUsage]).
     * Token and cost columns stay NULL until a turn reports them; NULL means not reported.
     */
    private fun createConversationUsage(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS conversation_usage(conversation_id TEXT PRIMARY KEY,prompt_tokens INTEGER,completion_tokens INTEGER,total_tokens INTEGER,cost REAL,turns INTEGER NOT NULL DEFAULT 0,cost_turns INTEGER NOT NULL DEFAULT 0)")
    }
    private fun ensureConversationUsage(db: SQLiteDatabase) = createConversationUsage(db)
    /** Adds one turn's reported usage to the conversation's totals. Unreported fields add nothing. */
    fun addUsage(conversationId:String,usage:TurnUsage) {
        val db=writableDatabase; ensureConversationUsage(db)
        val updated=(usageFor(conversationId,db) ?: ConversationUsage()).plus(usage)
        db.insertWithOnConflict("conversation_usage",null,ContentValues().apply {
            put("conversation_id",conversationId)
            updated.promptTokens?.let { put("prompt_tokens",it) } ?: putNull("prompt_tokens")
            updated.completionTokens?.let { put("completion_tokens",it) } ?: putNull("completion_tokens")
            updated.totalTokens?.let { put("total_tokens",it) } ?: putNull("total_tokens")
            updated.cost?.let { put("cost",it) } ?: putNull("cost")
            put("turns",updated.turns); put("cost_turns",updated.costTurns)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }
    /** The conversation's accumulated usage, or null when no turn reported any. */
    fun usageFor(conversationId:String):ConversationUsage? = usageFor(conversationId,writableDatabase)
    private fun usageFor(conversationId:String,db:SQLiteDatabase):ConversationUsage? {
        ensureConversationUsage(db)
        return db.rawQuery("SELECT prompt_tokens,completion_tokens,total_tokens,cost,turns,cost_turns FROM conversation_usage WHERE conversation_id=?",arrayOf(conversationId)).use { c ->
            if(!c.moveToFirst() || c.getInt(4)==0) null
            else ConversationUsage(
                if(c.isNull(0)) null else c.getLong(0),
                if(c.isNull(1)) null else c.getLong(1),
                if(c.isNull(2)) null else c.getLong(2),
                if(c.isNull(3)) null else c.getDouble(3),
                c.getInt(4), c.getInt(5))
        }
    }
    private fun createConversationGroups(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE conversation_groups(conversation_id TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, PRIMARY KEY(conversation_id, name))")
        db.execSQL("CREATE INDEX conversation_groups_name ON conversation_groups(name)")
    }
    fun recoverInterrupted() {
        writableDatabase.execSQL("UPDATE messages SET state='interrupted' WHERE state='streaming'")
        writableDatabase.execSQL("UPDATE messages SET state='unsent' WHERE state='queued'")
    }
    fun saveAccount(account:Account) {
        val json = JSONObject().put("name",account.name).put("provider",account.provider).put("baseUrl",account.baseUrl)
            .put("apiMode",account.apiMode).put("model",account.model).put("username",account.username)
            .put("sessionId",account.sessionId).put("customHeaders",account.customHeaders).put("customBody",account.customBody)
            .put("directory",account.directory).put("agent",account.agent).put("askFirst",account.askFirst).put("allowHttp",account.allowHttp)
        secrets.put(account.id,JSONObject().put("apiKey",account.apiKey).put("credential",account.credential).toString())
        writableDatabase.insertWithOnConflict("accounts",null,ContentValues().apply { put("id",account.id); put("payload",json.toString()) },SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun accounts():List<Account> = readableDatabase.rawQuery("SELECT id,payload FROM accounts ORDER BY rowid",null).use { c ->
        buildList { while(c.moveToNext()) {
            val id=c.getString(0); val j=JSONObject(c.getString(1)); val secret=JSONObject(secrets.get(id).ifEmpty { "{}" })
            add(Account(id=id,name=j.getString("name"),provider=j.getString("provider"),baseUrl=j.optString("baseUrl"),apiKey=secret.optString("apiKey"),credential=secret.optString("credential","token"),apiMode=j.optString("apiMode","chat_completions"),model=j.optString("model"),username=j.optString("username"),sessionId=j.optString("sessionId"),customHeaders=j.optString("customHeaders","{}"),customBody=j.optString("customBody","{}"),directory=j.optString("directory"),agent=j.optString("agent"),askFirst=j.optBoolean("askFirst",true),allowHttp=j.optBoolean("allowHttp")))
        } }
    }
    fun deleteAccount(id:String) { writableDatabase.delete("accounts","id=?",arrayOf(id)); secrets.remove(id) }
    private fun profileJson(p: Profile) = JSONObject().put("name",p.name).put("systemPrompt",p.systemPrompt).put("temperature",p.temperature).put("maxTokens",p.maxTokens).put("contextSize",p.contextSize).put("reasoningEffort",p.reasoningEffort).put("serverTools",JSONArray(p.serverTools)).put("streaming",p.streaming).put("accountId",p.accountId).put("model",p.model)

    private fun readProfile(id: String, j: JSONObject): Profile {
        val tools = j.optJSONArray("serverTools") ?: JSONArray()
        return Profile(id=id,name=j.getString("name"),systemPrompt=j.optString("systemPrompt"),temperature=j.optDouble("temperature",0.7),maxTokens=j.optInt("maxTokens",2048),contextSize=j.optInt("contextSize",4096),reasoningEffort=j.optString("reasoningEffort"),serverTools=List(tools.length()) { tools.getString(it) },streaming=j.optBoolean("streaming",true),accountId=j.optString("accountId"),model=j.optString("model"))
    }

    fun saveProfile(p: Profile) {
        writableDatabase.insertWithOnConflict("profiles",null,ContentValues().apply { put("id",p.id); put("payload",profileJson(p).toString()) },SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun profiles(): List<Profile> = readableDatabase.rawQuery("SELECT id,payload FROM profiles ORDER BY rowid",null).use { c ->
        buildList { while(c.moveToNext()) add(readProfile(c.getString(0), JSONObject(c.getString(1)))) }
    }

    fun setChatProfile(chat: String, profile: Profile?) {
        writableDatabase.update("conversations", ContentValues().apply {
            put("settings", profile?.let { profileJson(it).toString() })
        }, "id=?", arrayOf(chat))
    }

    fun chatProfile(chat: String): Profile? = readableDatabase.rawQuery(
        "SELECT profile_id,settings FROM conversations WHERE id=?", arrayOf(chat)
    ).use { c -> if (c.moveToFirst() && !c.isNull(1)) readProfile(c.getString(0), JSONObject(c.getString(1))) else null }

    fun deleteProfile(id:String) { writableDatabase.delete("profiles","id=?",arrayOf(id)) }
    fun newConversation(title:String,accountId:String,profileId:String):String {
        val id=UUID.randomUUID().toString()
        writableDatabase.insertOrThrow("conversations",null,ContentValues().apply { put("id",id);put("title",title);put("account_id",accountId);put("profile_id",profileId);put("updated",System.currentTimeMillis()) })
        return id
    }
    /** Active conversations only: archived ones are listed by [archivedConversations], so search here never surfaces them. */
    fun conversations(query:String=""):List<Conversation> = readableDatabase.rawQuery("SELECT id,title,account_id,profile_id,updated,draft,pinned,archived FROM conversations WHERE archived=0 AND (title LIKE ? ESCAPE '\\' OR id IN (SELECT conversation_id FROM messages WHERE content LIKE ? ESCAPE '\\')) ORDER BY pinned DESC, updated DESC",arrayOf("%${escapeLike(query)}%","%${escapeLike(query)}%")).use { c -> buildList { while(c.moveToNext()) add(Conversation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),c.getString(5),c.getInt(6)!=0,c.getInt(7)!=0)) } }
    /** Archived conversations, newest first. This is where archived items are found, including by search. */
    fun archivedConversations(query:String=""):List<Conversation> = readableDatabase.rawQuery("SELECT id,title,account_id,profile_id,updated,draft,pinned,archived FROM conversations WHERE archived=1 AND (title LIKE ? ESCAPE '\\' OR id IN (SELECT conversation_id FROM messages WHERE content LIKE ? ESCAPE '\\')) ORDER BY updated DESC",arrayOf("%${escapeLike(query)}%","%${escapeLike(query)}%")).use { c -> buildList { while(c.moveToNext()) add(Conversation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),c.getString(5),c.getInt(6)!=0,c.getInt(7)!=0)) } }
    /** Pins or unpins a conversation without changing its updated time, so pinning alone does not reorder unpinned history. */
    fun setPinned(id:String,pinned:Boolean) { writableDatabase.update("conversations",ContentValues().apply { put("pinned",if(pinned) 1 else 0) },"id=?",arrayOf(id)) }
    /** Archives or restores a conversation without changing its updated time or deleting anything, so restoring puts it back where it was. */
    fun setArchived(id:String,archived:Boolean) { writableDatabase.update("conversations",ContentValues().apply { put("archived",if(archived) 1 else 0) },"id=?",arrayOf(id)) }
    /** Finds a conversation by id whether it is archived or not, so an archived chat can still be read, restored or deleted. */
    fun conversation(id:String):Conversation? = readableDatabase.rawQuery("SELECT id,title,account_id,profile_id,updated,draft,pinned,archived FROM conversations WHERE id=?",arrayOf(id)).use { c -> if(c.moveToFirst()) Conversation(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getLong(4),c.getString(5),c.getInt(6)!=0,c.getInt(7)!=0) else null }
    fun groupsByConversation(): Map<String, List<String>> = readableDatabase.rawQuery(
        "SELECT conversation_id,name FROM conversation_groups ORDER BY name COLLATE NOCASE", null
    ).use { cursor ->
        val groups = mutableMapOf<String, MutableList<String>>()
        while (cursor.moveToNext()) {
            groups.getOrPut(cursor.getString(0)) { mutableListOf() }.add(cursor.getString(1))
        }
        groups
    }
    fun addConversationGroup(id: String, name: String) {
        val label = name.trim()
        require(label.isNotEmpty())
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO conversation_groups(conversation_id, name) " +
                "SELECT id, COALESCE((SELECT name FROM conversation_groups WHERE name=? LIMIT 1), ?) " +
                "FROM conversations WHERE id=?",
            arrayOf(label, label, id)
        )
    }
    fun removeConversationGroup(id: String, name: String) {
        writableDatabase.delete("conversation_groups", "conversation_id=? AND name=?", arrayOf(id, name))
    }
    fun setDraft(id:String,draft:String) { writableDatabase.update("conversations",ContentValues().apply { put("draft",draft) },"id=?",arrayOf(id)) }
    fun rename(id:String,title:String) { writableDatabase.update("conversations",ContentValues().apply { put("title",title);put("updated",System.currentTimeMillis()) },"id=?",arrayOf(id)) }
    fun setConversationAccount(id:String,accountId:String,profileId:String) { writableDatabase.update("conversations",ContentValues().apply { put("account_id",accountId);put("profile_id",profileId) },"id=?",arrayOf(id)) }
    fun addMessage(conversationId:String,message:ChatMessage,state:String="complete"):Long {
        val id=writableDatabase.insertOrThrow("messages",null,ContentValues().apply { put("conversation_id",conversationId);put("role",message.role);put("content",message.content);put("attachments",attachmentsJson(message.attachments).toString());put("state",state) })
        writableDatabase.update("conversations",ContentValues().apply { put("updated",System.currentTimeMillis()) },"id=?",arrayOf(conversationId))
        return id
    }
    fun updateMessage(id:Long,content:String,state:String) { writableDatabase.update("messages",ContentValues().apply { put("content",content);put("state",state) },"id=?",arrayOf(id.toString())) }
    fun messageState(id:Long):String = readableDatabase.rawQuery("SELECT state FROM messages WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) it.getString(0) else "" }
    fun messages(conversationId:String):List<ChatMessage> = readableDatabase.rawQuery("SELECT role,content,attachments FROM messages WHERE conversation_id=? ORDER BY id",arrayOf(conversationId)).use { c -> buildList { while(c.moveToNext()) add(ChatMessage(c.getString(0),c.getString(1),parseAttachments(c.getString(2)))) } }
    fun rows(conversationId:String):List<MessageRow> = readableDatabase.rawQuery("SELECT id,role,content,attachments,state FROM messages WHERE conversation_id=? ORDER BY id",arrayOf(conversationId)).use { c -> buildList { while(c.moveToNext()) add(MessageRow(c.getLong(0),ChatMessage(c.getString(1),c.getString(2),parseAttachments(c.getString(3))),c.getString(4))) } }
    /** Files of removed messages stay on disk until Menu, Storage deletes them. */
    fun attachmentPaths():Set<String> = readableDatabase.rawQuery("SELECT attachments FROM messages WHERE attachments!='[]'",null).use { c -> buildSet { while(c.moveToNext()) parseAttachments(c.getString(0)).forEach { add(it.path) } } }
    private fun createResponseDetails(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE conversations ADD COLUMN settings TEXT")
        db.execSQL("CREATE TABLE response_details(message_id INTEGER PRIMARY KEY,model TEXT NOT NULL,details TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER remove_response_details AFTER DELETE ON messages BEGIN DELETE FROM response_details WHERE message_id=old.id; END")
    }

    /** [seconds] is the whole turn, so a speed includes the wait for the first word. */
    fun recordResponse(id: Long, model: String, usage: TurnUsage?, seconds: Double? = null) {
        val details = listOfNotNull(
            usage?.promptTokens?.let { "Input tokens: $it" },
            usage?.completionTokens?.let { "Output tokens: $it" },
            usage?.totalTokens?.let { "Total tokens: $it" },
            usage?.cost?.let { "Cost in US dollars: $it" },
            seconds?.let { "Response time: %.1f seconds".format(java.util.Locale.US, it) },
            if (seconds != null && seconds > 0) usage?.completionTokens?.let { "Speed: %.1f output tokens per second".format(java.util.Locale.US, it / seconds) } else null,
        ).joinToString("\n")
        writableDatabase.execSQL("INSERT OR REPLACE INTO response_details SELECT id,?,? FROM messages WHERE id=?",
            arrayOf<Any>(model, details, id))
    }

    fun responseDetails(id: Long): String = readableDatabase.rawQuery(
        "SELECT model,details FROM response_details WHERE message_id=?", arrayOf(id.toString())
    ).use { cursor ->
        if (!cursor.moveToFirst()) "" else listOf(
            cursor.getString(0).takeIf { it.isNotBlank() }?.let { "Model: $it" }.orEmpty(),
            cursor.getString(1)
        ).filter { it.isNotEmpty() }.joinToString("\n")
    }

    fun deleteFrom(conversationId: String, id: Long): Int {
        require(id > 0)
        return writableDatabase.delete("messages",
            "conversation_id=? AND id>=? AND EXISTS (SELECT 1 FROM messages WHERE conversation_id=? AND id=?)",
            arrayOf(conversationId, id.toString(), conversationId, id.toString()))
    }

    fun deleteMessage(id:Long) { writableDatabase.delete("messages","id=?",arrayOf(id.toString())) }
    fun deleteMessagesAfter(conversationId:String,id:Long) { writableDatabase.delete("messages","conversation_id=? AND id>?",arrayOf(conversationId,id.toString())) }
    fun deleteConversation(id:String) {
        val db=writableDatabase; db.beginTransaction()
        try {
            db.delete("conversation_groups", "conversation_id=?", arrayOf(id))
            ensureConversationUsage(db)
            db.delete("conversation_usage", "conversation_id=?", arrayOf(id))
            db.delete("messages", "conversation_id=?", arrayOf(id))
            db.delete("conversations", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
    fun savePrompt(title:String,body:String) {
        val next=readableDatabase.rawQuery("SELECT COALESCE(MAX(position)+1,0) FROM prompts",null).use { it.moveToFirst(); it.getInt(0) }
        writableDatabase.insertOrThrow("prompts",null,ContentValues().apply { put("id",UUID.randomUUID().toString());put("title",title);put("body",body);put("position",next) })
    }
    fun prompts():List<Pair<String,String>> = readableDatabase.rawQuery("SELECT title,body FROM prompts ORDER BY position,title",null).use { c -> buildList { while(c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
    fun deletePrompt(title:String) { writableDatabase.delete("prompts","title=?",arrayOf(title)) }
    fun updatePrompt(oldTitle:String,title:String,body:String) { writableDatabase.update("prompts",ContentValues().apply { put("title",title);put("body",body) },"title=?",arrayOf(oldTitle)) }
    /** Moves the prompt titled [title] [step] places; returns false at either end. */
    fun movePrompt(title:String,step:Int):Boolean {
        val order=readableDatabase.rawQuery("SELECT id,title FROM prompts ORDER BY position,title",null).use { c -> buildList { while(c.moveToNext()) add(c.getString(0) to c.getString(1)) } }.toMutableList()
        val from=order.indexOfFirst { it.second==title }
        val to=from+step
        if(from<0 || to !in order.indices) return false
        order.add(to,order.removeAt(from))
        val db=writableDatabase; db.beginTransaction()
        try { order.forEachIndexed { i,(id,_) -> db.update("prompts",ContentValues().apply { put("position",i) },"id=?",arrayOf(id)) }; db.setTransactionSuccessful() } finally { db.endTransaction() }
        return true
    }
    private fun escapeLike(s:String)=s.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")
    private fun attachmentsJson(list:List<Attachment>)=JSONArray().apply { list.forEach { put(JSONObject().put("name",it.name).put("mimeType",it.mimeType).put("path",it.path)) } }
    private fun parseAttachments(s:String):List<Attachment> { val a=JSONArray(s);return List(a.length()) { val j=a.getJSONObject(it); Attachment(j.getString("name"),j.getString("mimeType"),File(j.getString("path")).canonicalPath.also { path -> require(path.startsWith(files.canonicalPath+File.separator)) { "Invalid stored attachment" } }) } }
}
