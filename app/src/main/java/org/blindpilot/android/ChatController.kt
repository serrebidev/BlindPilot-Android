package org.blindpilot.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.blindpilot.android.actions.ActionLoop
import org.blindpilot.android.actions.DeviceAccessibilityService
import org.blindpilot.android.actions.TaskService
import org.blindpilot.android.agent.AgentTool
import org.blindpilot.android.agent.ClaudeBackend
import org.blindpilot.android.agent.CodexBackend
import org.blindpilot.android.agent.LocalAgent
import org.blindpilot.android.agent.OpenCodeBackend
import org.blindpilot.android.backends.CloudBackend
import org.blindpilot.android.backends.HermesBackend
import org.blindpilot.android.backends.ChatGptAuth
import org.blindpilot.android.core.*
import org.blindpilot.android.data.AutoArchiveMode
import org.blindpilot.android.data.AutoArchiver
import org.blindpilot.android.data.Store
import org.blindpilot.android.local.LocalBackend
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class ChatController private constructor(private val context:Context) {
    val store = Store(context)
    val preferences = context.getSharedPreferences("settings",Context.MODE_PRIVATE)
    val executor = Executors.newCachedThreadPool()
    val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    /** Running work keyed by conversation id, or [OPERATION] for work outside a chat. */
    private class Task(val cancellation:Cancellation,val exclusive:Boolean) {
        val started=System.currentTimeMillis()
        @Volatile var lastNews=started
        /** Set once per silence, so a quiet task is mentioned once. */
        @Volatile var quietSaid=false
    }
    private val tasks = ConcurrentHashMap<String,Task>()
    private val chatStatus = ConcurrentHashMap<String,String>()
    /** Thinking behind each chat's latest response. Shown, never saved, replaced by the next turn. */
    private class Thinking(val responseId:Long) { val text=StringBuilder() }
    private val thinking = ConcurrentHashMap<String,Thinking>()
    /** Tool and subagent rows of each chat's latest response, in arrival order. Shown, never saved, replaced by the next turn. */
    private class Activities(val responseId:Long) { val rows=mutableListOf<ToolActivity>() }
    private val activities = ConcurrentHashMap<String,Activities>()
    /** Per-conversation usage totals in memory, mirrored to the store as each turn reports usage. */
    private val usageTotals = ConcurrentHashMap<String,ConversationUsage>()
    /** The conversation's accumulated reported usage, or null when no turn reported any. */
    fun conversationUsage(conversationId:String):ConversationUsage? =
        usageTotals[conversationId] ?: store.usageFor(conversationId)?.also { usageTotals[conversationId]=it }
    private val local by lazy { LocalBackend(context) }
    val localAgent by lazy { LocalAgent(context) }
    /** Requests behind the messages stored as queued, by message id. */
    private val queued = ConcurrentHashMap<Long,ChatRequest>()
    /** Chats whose current answer was stopped to make room for the next message. */
    private val interrupting = ConcurrentHashMap.newKeySet<String>()
    private val asking = ReentrantLock()
    // One instance keeps model metadata from the last model list for capability checks.
    private val cloud by lazy { CloudBackend(chatGptToken={ a,c -> auth.accessToken(a,c) }) }
    val busy get() = tasks.isNotEmpty()
    fun running(conversationId:String) = conversationId.isNotEmpty() && tasks.containsKey(conversationId)
    fun runningChats():Set<String> = tasks.keys - OPERATION
    val operationRunning get() = tasks.containsKey(OPERATION)
    /** The status line speaks for the chat on screen; other chats keep theirs in [statusOf]. */
    @Volatile var status = "Ready"; private set
    @Volatile var viewing = ""
    fun statusOf(conversationId:String) = chatStatus[conversationId]
    fun thinking(conversationId:String):Pair<Long,String>? = thinking[conversationId]?.let { t -> t.responseId to synchronized(t.text) { t.text.toString() } }
    /** The latest response's id and its tool and subagent rows, or null when it used none. */
    fun activities(conversationId:String):Pair<Long,List<ToolActivity>>? = activities[conversationId]?.takeIf { synchronized(it.rows) { it.rows.isNotEmpty() } }
        ?.let { a -> a.responseId to synchronized(a.rows) { a.rows.toList() } }
    @Volatile var revision = 0; private set
    @Volatile var pending:PendingQuestion? = null; private set
    /** True while the main screen is showing; finished tasks notify only when it is not. */
    @Volatile var foreground = false
    private val tones by lazy { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION,70) }.getOrNull() }
    val diagnostics = Diagnostics(context.filesDir)
    private val workingTones by lazy { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION,40) }.getOrNull() }
    private val working = WorkingSound(main,{ sound("working") },{ preferences.getString(PREF_WORKING_SOUND,"0")?.toLongOrNull() ?: 0L })
    fun sound(event:String, chat:String = viewing, preview:Int? = null) {
        if (preview == null && event != "working" && !preferences.getBoolean("sounds_$chat",preferences.getBoolean(PREF_SOUNDS,false))) return
        val pack = preferences.getInt("sound_pack", 0)
        val index = preview ?: preferences.getInt("tone_${pack}_$event",defaultSounds[event] ?: 0)
        val tone = tonesByIndex.getOrNull(index) ?: return
        if (tone >= 0) runCatching {
            if (event == "working") workingTones?.startTone(tone,60) else tones?.startTone(tone,150)
        }
    }
    @Volatile var toolStatus = ""; private set
    /** Optional short vibration mirroring the sent and finished sound events. Off unless chosen in Preferences; independent of the sounds preference. */
    fun buzz() {
        if(!preferences.getBoolean(PREF_HAPTICS,false)) return
        runCatching {
            val vibrator=if(Build.VERSION.SDK_INT>=31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                else context.getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createOneShot(60,VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
    private fun finished(conversationId:String,ok:Boolean,text:String) {
        sound(if(ok) "complete" else "error",conversationId)
        buzz()
        if(foreground || !preferences.getBoolean(PREF_NOTIFY,true)) return
        val manager=context.getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(RESULTS,"Finished tasks",NotificationManager.IMPORTANCE_DEFAULT))
        val open=PendingIntent.getActivity(context,conversationId.hashCode(),Intent(context,MainActivity::class.java).putExtra(EXTRA_CONVERSATION,conversationId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title=store.conversation(conversationId)?.title ?: "BlindPilot"
        manager.notify(RESULTS,conversationId.hashCode(),Notification.Builder(context,RESULTS).setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(text.take(200)).setContentIntent(open).setAutoCancel(true).build())
    }
    /** Posts the same finished-task notification a chat run gets; used by scheduled runs in schedule/ScheduleRunner. */
    fun notifyFinished(conversationId:String,ok:Boolean,text:String) = finished(conversationId,ok,text)
    val auth by lazy { ChatGptAuth(context,onCredentials={ account -> store.saveAccount(account) }) }
    init {
        store.recoverInterrupted()
        autoArchiveConversations()
        if(store.profiles().isEmpty()) store.saveProfile(Profile())
        diagnostics.record("Started BlindPilot "+(runCatching { context.packageManager.getPackageInfo(context.packageName,0).versionName }.getOrNull() ?: "unknown"))
        listen { working.update(busy) }
        var lastLoggedStatus=status
        listen { val current=status; if(current!=lastLoggedStatus) { lastLoggedStatus=current; diagnostics.record(current) } }
    }
    /**
     * One auto-archive pass, at startup only. Applies the rule chosen in Preferences (off by
     * default), skipping conversations that are open (the open_chats list MainActivity keeps in
     * these same preferences), currently running, or pinned. Archiving is reversible and this
     * never deletes a conversation.
     */
    private fun autoArchiveConversations() {
        val mode = runCatching { AutoArchiveMode.valueOf(preferences.getString(PREF_AUTO_ARCHIVE_MODE, AutoArchiveMode.OFF.name) ?: AutoArchiveMode.OFF.name) }.getOrDefault(AutoArchiveMode.OFF)
        if (mode == AutoArchiveMode.OFF) return
        val value = preferences.getInt(PREF_AUTO_ARCHIVE_VALUE, 30)
        val open = preferences.getString("open_chats", "").orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
        val exempt = open + runningChats() + listOfNotNull(viewing.takeIf { it.isNotEmpty() })
        AutoArchiver.select(store.conversations(), mode, value, exempt, System.currentTimeMillis()).forEach { store.setArchived(it.id, true) }
    }
    fun listen(listener:()->Unit) { listeners.add(listener) }
    fun unlisten(listener:()->Unit) { listeners.remove(listener) }
    private fun changed() { main.post { listeners.forEach { it() } } }
    /** Stops everything, as the notification's Stop does. */
    fun stop() { tasks.values.forEach { it.cancellation.cancel() }; pending?.answer(null); status="Stopping"; changed() }
    /** Stops one chat's task, or [OPERATION]. */
    fun stop(key:String) {
        val task=tasks[key] ?: return
        task.cancellation.cancel(); if(task.exclusive) pending?.answer(null)
        chatStatus[key]="Stopping"; status="Stopping"; changed()
    }
    private fun chatStatus(conversationId:String,value:String) { chatStatus[conversationId]=value; if(conversationId==viewing) status=value; changed() }
    /** The agent session behind a chat, or blank. Another account's session is never used. */
    fun agentSession(conversationId:String,account:Account):String {
        val saved=preferences.getString("agent_session_$conversationId","").orEmpty()
        return if(saved.substringBefore(' ')==account.id) saved.substringAfter(' ',"") else ""
    }
    /** A blank [session] forgets it: the next message starts a new one and hands the conversation over. */
    fun setAgentSession(conversationId:String,account:Account?,session:String) =
        preferences.edit().apply { if(account==null || session.isEmpty()) remove("agent_session_$conversationId") else putString("agent_session_$conversationId","${account.id} $session") }.apply()
    fun agent(account:Account,cancel:Cancellation=Cancellation(),onSession:(String)->Unit={}) = OpenCodeBackend(
        onQuestion={ q -> ask(q.text,q.choices,false,cancel,q.multiSelect) },onSession=onSession,
        resolve={ a,c -> if(a.provider==Account.LOCAL_AGENT) localAgent.connect(a,c) else a })
    internal fun claude(cancel:Cancellation=Cancellation(),onSession:(String)->Unit={}) = ClaudeBackend({ q -> ask(q.text,q.choices,false,cancel,q.multiSelect) },onSession,{ toolLog(AgentTool.CLAUDE) }) { folder,arguments,variables -> localAgent.start(AgentTool.CLAUDE,folder,arguments,variables) }
    internal fun codex(cancel:Cancellation=Cancellation(),onSession:(String)->Unit={}) = CodexBackend({ q -> ask(q.text,q.choices,false,cancel,q.multiSelect) },onSession,{ toolLog(AgentTool.CODEX) }) { folder,arguments,variables -> localAgent.start(AgentTool.CODEX,folder,arguments,variables) }
    private fun toolLog(tool:AgentTool) = localAgent.errors(tool).takeIf { it.isFile }?.readText().orEmpty()
    /** Keeps the app and its programs running while the user is elsewhere, such as in the browser to sign in. */
    fun <T> kept(cancel:Cancellation,work:()->T):T { TaskService.start(context,cancel);try { return work() } finally { TaskService.stop(context,cancel) } }
    /** Open terminals, which need the on-device agent's server. */
    val terminals=java.util.concurrent.atomic.AtomicInteger()
    /** The on-device agent's server uses memory, so it ends ten minutes after its last task. */
    private val stopIdleAgent=Runnable { if(busy || terminals.get()>0) idleAgent() else executor.execute { if(!busy) localAgent.stop() } }
    fun idleAgent() { main.removeCallbacks(stopIdleAgent);main.postDelayed(stopIdleAgent,TimeUnit.MINUTES.toMillis(10)) }
    fun backend(account:Account,cancel:Cancellation=Cancellation(),onSession:(String)->Unit={}):ChatBackend = when(account.provider) {
        Account.REMOTE_AGENT, Account.LOCAL_AGENT -> agent(account,cancel,onSession)
        Account.CLAUDE_AGENT -> claude(cancel,onSession)
        Account.CODEX_AGENT -> codex(cancel,onSession)
        "local" -> local
        "hermes" -> HermesBackend(onQuestion={ q ->
            ask(q.text,q.choices,q.secret,cancel,q.multiSelect)
                ?: if(q.kind.contains("approval")) "deny" else throw java.io.InterruptedIOException("Question cancelled")
        },onSession={ id ->
            val latest=store.accounts().find { it.id==account.id } ?: account
            store.saveAccount(latest.copy(sessionId=id))
        })
        "samsung" -> throw IllegalStateException("Samsung SDK access is pending. This backend will be available after the authorized SDK is integrated.")
        else -> cloud
    }
    /** Claims [key] for new work, or throws a message that says what is in the way. */
    private fun claim(key:String,exclusive:Boolean):Cancellation = synchronized(tasks) {
        check(!tasks.containsKey(key)) { if(key==OPERATION) "A task is already running" else "This chat is already working. Choose Stop first." }
        check(tasks.values.none { it.exclusive }) { "Another task must finish first. Choose Stop or wait for it." }
        check(!exclusive || tasks.isEmpty()) { "This runs on its own. Wait for the other chats to finish, or stop them." }
        Cancellation().also { tasks[key]=Task(it,exclusive) }
    }
    /** [saveUser] is false when answering a user message already stored, as in regenerate or resend. */
    fun send(conversationId:String,request:ChatRequest,deviceActions:Boolean,saveUser:Boolean=true) {
        // Device control, the on-device model and Hermes questions each hold one shared resource, so they run alone.
        require(!deviceActions || !request.account.isAgent) { "Coding agents work on projects and cannot operate this device. Clear Let the model operate this device, or choose another account." }
        val exclusive=deviceActions || request.account.provider in setOf("local","hermes","samsung")
        val cancel=claim(conversationId,exclusive)
        viewing=conversationId; thinking.remove(conversationId); activities.remove(conversationId)
        try {
            if(saveUser) store.addMessage(conversationId,request.messages.last())
            val responseId=store.addMessage(conversationId,ChatMessage("assistant",""),"streaming")
            chatStatus(conversationId,"Working")
            executor.execute { run(conversationId,responseId,withSharedInstructions(request),deviceActions,cancel) }
            main.removeCallbacks(quietWatch);main.postDelayed(quietWatch,QUIET_CHECK)
            buzz()
        } catch(e:Exception) { tasks.remove(conversationId); changed(); throw e }
    }
    /** The instructions in Preferences come before every profile's own. */
    fun withSharedInstructions(request:ChatRequest):ChatRequest {
        val shared=preferences.getString(PREF_SHARED_INSTRUCTIONS,"").orEmpty().trim()
        return if(shared.isEmpty()) request else request.copy(profile=request.profile.copy(systemPrompt=(shared+"\n\n"+request.profile.systemPrompt).trim()))
    }
    /** Keeps [request]'s last message for when the current answer ends; [interrupt] ends that answer now. */
    fun queue(conversationId:String,request:ChatRequest,interrupt:Boolean) {
        synchronized(queued) {
            check(running(conversationId)) { "The answer just finished. Choose Send again." }
            queued[store.addMessage(conversationId,request.messages.last(),"queued")]=request
        }
        if(interrupt) { interrupting.add(conversationId);stop(conversationId) } else chatStatus(conversationId,"Your message is queued. It is sent after the current answer.")
    }
    /** Sends the chat's next queued message, or hands them all back when the answer did not end well. */
    private fun sendQueued(conversationId:String,proceed:Boolean) {
        val waiting=store.rows(conversationId).filter { it.state=="queued" }
        val next=waiting.firstOrNull() ?: return
        val request=queued.remove(next.id)
        try {
            check(proceed && request!=null) { "Your queued message was not sent. Use Resend on it to send it." }
            store.updateMessage(next.id,next.message.content,"complete")
            send(conversationId,request!!.copy(messages=store.rows(conversationId).filter { it.id<=next.id && it.state=="complete" }.map { it.message }),deviceActions=false,saveUser=false)
        } catch(e:Exception) {
            waiting.forEach { store.updateMessage(it.id,it.message.content,"unsent");queued.remove(it.id) }
            chatStatus(conversationId,"${statusOf(conversationId).orEmpty()} ${safeError(e)}".trim())
        }
    }
    private val quietWatch=object:Runnable { override fun run() {
        val now=System.currentTimeMillis()
        tasks.forEach { (key,task) -> if(key!=OPERATION && pending==null && !task.quietSaid && now-task.lastNews>=QUIET_AFTER) {
            task.quietSaid=true;chatStatus(key,"Still working. No news for ${spoken(now-task.lastNews)}.")
        } }
        if(tasks.isNotEmpty()) main.postDelayed(this,QUIET_CHECK)
    } }
    /** What each running chat is doing, for how long, and when it last reported something. */
    fun taskReport():String {
        val now=System.currentTimeMillis()
        return tasks.entries.joinToString("\n\n") { (key,task) ->
            val name=if(key==OPERATION) status else "${store.conversation(key)?.title ?: "Chat"}: ${statusOf(key) ?: "Working"}"
            "$name\nRunning for ${spoken(now-task.started)}." + if(key==OPERATION) "" else " Last news ${spoken(now-task.lastNews)} ago."
        }.ifEmpty { "Nothing is running." }
    }
    private fun run(conversationId:String,responseId:Long,request:ChatRequest,deviceActions:Boolean,cancel:Cancellation) {
        val text=StringBuilder();var savedAt=0L
        val started=System.nanoTime();var used:TurnUsage?=null;var succeeded=false
        val task=tasks[conversationId]
        try {
            TaskService.start(context,cancel,deviceActions)
            val model = if (request.account.provider == "local") java.io.File(request.account.model).name else request.account.model
            store.recordResponse(responseId, model, null)
            val account=if(request.account.isAgent) request.account.copy(sessionId=agentSession(conversationId,request.account)) else request.account
            val backend=backend(account,cancel) { setAgentSession(conversationId,account,it) }
            val events:(GenerationEvent)->Unit={ event ->
                task?.lastNews=System.currentTimeMillis();task?.quietSaid=false
                event.usage?.let { turn ->
                    used=turn
                    usageTotals[conversationId]=(usageTotals[conversationId] ?: store.usageFor(conversationId) ?: ConversationUsage()).plus(turn)
                    store.addUsage(conversationId,turn)
                    store.recordResponse(responseId, model, turn)
                }
                if(event.text.isNotEmpty()) text.append(event.text)
                if(event.reasoning.isNotEmpty()) {
                    val started=!thinking.containsKey(conversationId)
                    val t=thinking.getOrPut(conversationId) { Thinking(responseId) }
                    synchronized(t.text) { t.text.append(event.reasoning) }
                    // Said once when it starts; the words are on screen to read, not streamed aloud.
                    if(started) { sound("thinking",conversationId); chatStatus(conversationId,"Thinking") }
                }
                if(event.kind!=GenerationEventKind.STATUS && event.toolName.isNotBlank()) {
                    // One row per tool or subagent; a completion event closes its still-running row.
                    // The status line below still announces the start, exactly as before.
                    val a=activities.getOrPut(conversationId) { Activities(responseId) }
                    synchronized(a.rows) {
                        val subagent=event.kind==GenerationEventKind.SUBAGENT
                        val open=a.rows.indexOfLast { it.name==event.toolName && it.subagent==subagent && it.state==ActivityState.RUNNING }
                        if(event.toolDone && open>=0) a.rows[open]=a.rows[open].copy(state=ActivityState.DONE,summary=event.toolSummary.ifBlank { a.rows[open].summary })
                        else a.rows+=ToolActivity(event.toolName,event.toolSummary,subagent,if(event.toolDone) ActivityState.DONE else ActivityState.RUNNING)
                    }
                }
                if(event.status.isNotEmpty()) {
                    if(event.toolName.isNotBlank() && conversationId == viewing) {
                        toolStatus = event.status
                        if (!event.toolDone) sound("tool",conversationId)
                    }
                    chatStatus(conversationId,event.status)
                }
                if(System.currentTimeMillis()-savedAt>750) { store.updateMessage(responseId,text.toString(),"streaming");savedAt=System.currentTimeMillis();changed() }
            }
            val result=if(deviceActions) {
                val service=DeviceAccessibilityService.current ?: error("Enable BlindPilot device assistance in Android Accessibility settings first.")
                ActionLoop(service,backend,{ description -> ask(description,listOf("Allow","Deny"),false,cancel)=="Allow" }).run(request,cancel,events)
            } else backend.generate(request.copy(account=account),cancel,events)
            store.recordResponse(responseId,model,used,(System.nanoTime()-started)/1e9)
            store.updateMessage(responseId,result,"complete");succeeded=true
            done(conversationId,"Response complete")
            finished(conversationId,true,"Response complete")
        } catch(e:Exception) {
            val stopped=cancel.cancelled
            val message=if(stopped) "Stopped. Completed actions are not undone." else "Error: ${safeError(e)}"
            store.updateMessage(responseId,if(text.isEmpty()) message else "$text\n\n$message",if(stopped) "interrupted" else "error")
            done(conversationId,if(stopped) "Stopped" else message)
            if(!stopped) finished(conversationId,false,message) else sound("stop",conversationId)
        } finally {
            // Nothing is still running once the turn ends, however it ended.
            activities[conversationId]?.let { a -> synchronized(a.rows) { for(i in a.rows.indices) if(a.rows[i].state==ActivityState.RUNNING) a.rows[i]=a.rows[i].copy(state=ActivityState.DONE) } }
            val interrupted=interrupting.remove(conversationId)
            synchronized(queued) { tasks.remove(conversationId) }
            revision++;changed()
            // Posted after the listeners above, so the finished answer is shown before the next one starts.
            main.post { sendQueued(conversationId,succeeded || interrupted) }
            TaskService.stop(context,cancel)
            if(request.account.provider==Account.LOCAL_AGENT) idleAgent()
        }
    }
    /** A chat off screen announces its end by name, so a background result is not missed. */
    private fun done(conversationId:String,value:String) {
        chatStatus[conversationId]=value
        status=if(conversationId==viewing) value else "${store.conversation(conversationId)?.title ?: "Another chat"}: $value"
    }
    fun ask(text:String,choices:List<String>,secret:Boolean,cancel:Cancellation,multiSelect:Boolean=false):String? {
        // Two chats can ask at once; the second waits its turn.
        while(!asking.tryLock(200,TimeUnit.MILLISECONDS)) cancel.check()
        try { return askNow(text,choices,secret,cancel,multiSelect) } finally { asking.unlock() }
    }
    private fun askNow(text:String,choices:List<String>,secret:Boolean,cancel:Cancellation,multiSelect:Boolean):String? {
        cancel.check()
        val question=PendingQuestion(text,choices,secret,multiSelect)
        sound("question");pending=question;status="Your answer is needed";changed()
        main.post {
            val intent=Intent(context,QuestionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            try { (DeviceAccessibilityService.current ?: context).startActivity(intent) } catch(_:Exception) { status="Open BlindPilot to answer the pending question";changed() }
        }
        // Android can refuse to open a screen from the background, so the question is also a notification.
        val manager=context.getSystemService(NotificationManager::class.java)
        if(!foreground && manager.areNotificationsEnabled()) {
            manager.createNotificationChannel(NotificationChannel(QUESTIONS,"Questions that need your answer",NotificationManager.IMPORTANCE_HIGH))
            manager.notify(QUESTIONS,0,Notification.Builder(context,QUESTIONS).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle("Your answer is needed")
                .setContentText(if(secret) "Open BlindPilot to answer." else text.take(200)).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context,2,Intent(context,QuestionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),PendingIntent.FLAG_IMMUTABLE)).build())
        }
        try {
            val deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(10)
            while(!question.latch.await(200,TimeUnit.MILLISECONDS)) { cancel.check();check(System.nanoTime()<deadline) { "Question timed out. No action was approved." } }
            cancel.check()
            return question.result
        } finally { pending=null;manager.cancel(QUESTIONS,0);changed() }
    }
    fun beginOperation(label:String,operation:(Cancellation)->String) {
        val cancel=claim(OPERATION,exclusive=false);status=label;changed()
        executor.execute { try { status=operation(cancel) } catch(e:Exception) { status=if(cancel.cancelled) "Stopped" else "Error: ${safeError(e)}" } finally { tasks.remove(OPERATION);revision++;changed() } }
    }
    fun updateStatus(value:String) { status=value;changed() }
    fun unloadLocal() = local.unload()
    companion object {
        // Holds only the application context.
        @SuppressLint("StaticFieldLeak") @Volatile private var instance:ChatController?=null
        const val PREF_READ_BACK="read_back"
        const val PREF_SOUNDS="sounds"
        const val PREF_NOTIFY="notify_done"
        const val PREF_CHECK_UPDATES="check_updates"
        const val PREF_WORKING_SOUND="working_sound"
        const val PREF_AUTO_ARCHIVE_MODE="auto_archive_mode"
        const val PREF_AUTO_ARCHIVE_VALUE="auto_archive_value"
        /** Theme preference: one of [AppTheme.LIGHT], [AppTheme.DARK], [AppTheme.SYSTEM]. Defaults to light. */
        const val PREF_THEME="theme"
        const val PREF_TEXT_SIZE="text_size"
        const val PREF_ENTER_TO_SEND="enter_to_send"
        const val PREF_HAPTICS="haptics"
        const val EXTRA_CONVERSATION="conversation"
        /** Task key for work outside a chat: downloads, sign-in, compacting, asides. */
        const val OPERATION="\u0000operation"
        private const val RESULTS="results"
        private const val QUESTIONS="questions"
        const val PREF_SHARED_INSTRUCTIONS="shared_instructions"
        /** What Send does while the chat is working: "queue" (default), "interrupt" or "refuse". */
        const val PREF_WHEN_BUSY="when_busy"
        /** Compact before sending when a chat is longer than this many thousand tokens; 0 is off. */
        const val PREF_AUTO_COMPACT="auto_compact"
        private const val QUIET_CHECK=30_000L
        private const val QUIET_AFTER=120_000L
        fun spoken(milliseconds:Long):String {
            val seconds=milliseconds/1000
            fun unit(n:Long,name:String)="$n $name${if(n==1L) "" else "s"}"
            return if(seconds<60) unit(seconds,"second") else if(seconds<3600) unit(seconds/60,"minute") else unit(seconds/3600,"hour")+" "+unit(seconds/60%60,"minute")
        }
        fun get(context:Context):ChatController = instance ?: synchronized(this) { instance ?: ChatController(context.applicationContext).also { instance=it } }
        fun safeError(error:Throwable):String {
            val raw=error.message ?: error.javaClass.simpleName
            return raw.replace(Regex("(?i)(bearer\\s+|token=|ticket=|api[_-]?key=)[^\\s&]+"),"$1[redacted]").take(800)
        }
    }
}

class PendingQuestion(val text:String,val choices:List<String>,val secret:Boolean,val multiSelect:Boolean) {
    val latch=CountDownLatch(1)
    @Volatile var result:String?=null;private set
    @Synchronized fun answer(value:String?) { if(latch.count==0L)return;result=value;latch.countDown() }
}
