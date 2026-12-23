package org.blindpilot.android.schedule

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.blindpilot.android.ChatController
import org.blindpilot.android.MainActivity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Scheduled prompts: list, editor, and run history.
 *
 * Native Views only, every control labelled, every state also present as text.
 * Schedules run plain chat prompts on cloud or on-device accounts only: no
 * device actions, no Hermes, nothing auto-approved. See ScheduleRunner.
 */
class ScheduleActivity : Activity() {
    private lateinit var controller: ChatController
    private lateinit var scheduleStore: ScheduleStore
    private lateinit var statusView: TextView
    private lateinit var exactWarning: TextView
    private lateinit var exactButton: Button
    private lateinit var adapter: ArrayAdapter<String>
    private var schedules = listOf<Schedule>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ChatController.get(this)
        scheduleStore = ScheduleStore(this)
        scheduleStore.reconcileStaleRuns(keepIds = ScheduleRunner.liveRunIds())
        ScheduleAlarms.rescheduleAll(this)
        setContentView(layout())
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) refresh()
    }

    override fun onDestroy() {
        if (::scheduleStore.isInitialized) scheduleStore.close()
        super.onDestroy()
    }

    // Layout

    private fun layout(): View {
        val pad = dp(12)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); fitsSystemWindows = true }
        root.addView(TextView(this).apply { text = "Scheduled prompts"; textSize = 22f; isAccessibilityHeading = true })
        root.addView(TextView(this).apply {
            text = "Scheduled prompts run on their own at the set time. They are plain questions to a cloud or on-device account: " +
                "no device actions, no Hermes, and nothing is ever approved automatically. The answer arrives as a new conversation, " +
                "with the usual finished-task notification."
            setPadding(0, dp(4), 0, dp(4))
        })
        statusView = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; setPadding(0, dp(4), 0, dp(4)) }
        root.addView(statusView)
        exactWarning = TextView(this)
        root.addView(exactWarning)
        exactButton = button("Allow exact alarms in Android settings") { openExactAlarmSettings() }
        root.addView(exactButton)
        root.addView(row(button("New schedule") { editSchedule(null) }, button("Run history") { showRunHistory(null) }))
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        val empty = TextView(this).apply { text = "No schedules yet. Choose New schedule to add one."; setPadding(0, pad, 0, pad) }
        val list = ListView(this).apply {
            contentDescription = "Schedules"
            adapter = this@ScheduleActivity.adapter
            emptyView = empty
            setOnItemClickListener { _, _, position, _ -> schedules.getOrNull(position)?.let { scheduleActions(it) } }
            setOnItemLongClickListener { _, _, position, _ -> schedules.getOrNull(position)?.let { scheduleActions(it) }; true }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(empty)
        return root
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }
    private fun labeled(label: String, field: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (field.id == View.NO_ID) field.id = View.generateViewId()
        addView(TextView(context).apply { text = label; labelFor = field.id })
        addView(field)
    }
    private fun input(value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply { setText(value); inputType = type }
    private fun spinner(options: List<String>, selectedIndex: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, options)
        setSelection(selectedIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0)))
    }
    private fun say(message: String) { statusView.text = message }

    // List

    private fun refresh() {
        schedules = scheduleStore.schedules()
        val accounts = controller.store.accounts().associateBy { it.id }
        val profiles = controller.store.profiles().associateBy { it.id }
        adapter.clear()
        adapter.addAll(schedules.map { schedule ->
            val accountName = accounts[schedule.accountId]?.name ?: "account no longer exists"
            val profileName = profiles[schedule.profileId]?.name ?: "profile no longer exists"
            "${schedule.displayName}, ${if (schedule.enabled) "enabled" else "disabled"}, " +
                "${ScheduleAlarms.describeNextRun(this, schedule)} Account: $accountName. Profile: $profileName."
        })
        val warning = ScheduleAlarms.exactAlarmError(this)
        exactWarning.text = warning.orEmpty()
        val showExact = warning != null && schedules.any { it.enabled }
        exactWarning.visibility = if (showExact) View.VISIBLE else View.GONE
        exactButton.visibility = if (showExact) View.VISIBLE else View.GONE
    }

    private fun openExactAlarmSettings() {
        for (intent in ScheduleAlarms.exactAlarmSettingsIntents(this)) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        say("Android settings could not be opened. Allow exact alarms for BlindPilot in Android settings, Apps, BlindPilot, Alarms and reminders.")
    }

    private fun scheduleActions(schedule: Schedule) {
        val actions = listOf<Pair<String, () -> Unit>>(
            "Edit" to { editSchedule(schedule) },
            "Run now" to { runNow(schedule) },
            (if (schedule.enabled) "Disable" else "Enable") to {
                scheduleStore.setEnabled(schedule.id, !schedule.enabled)
                scheduleStore.schedule(schedule.id)?.let { ScheduleAlarms.reschedule(this, scheduleStore, it) }
                refresh()
                say("${schedule.displayName} ${if (schedule.enabled) "disabled" else "enabled"}")
            },
            "Run history" to { showRunHistory(schedule) },
            "Delete" to {
                AlertDialog.Builder(this).setTitle("Confirm")
                    .setMessage("Delete schedule ${schedule.displayName}? Its run history is deleted too. Conversations it created are kept.")
                    .setPositiveButton("Yes") { _, _ ->
                        ScheduleAlarms.cancel(this, schedule.id)
                        scheduleStore.delete(schedule.id)
                        refresh()
                        say("Schedule deleted")
                    }
                    .setNegativeButton("No", null).show()
            },
        )
        pick(schedule.displayName, actions.map { it.first }) { actions[it].second() }
    }

    private fun runNow(schedule: Schedule) {
        say("Running ${schedule.displayName} now.")
        val appContext = applicationContext
        Thread {
            val run = runCatching { ScheduleRunner.runNow(appContext, schedule.id, automatic = false) }.getOrNull()
            runOnUiThread {
                if (!isDestroyed) {
                    refresh()
                    say(
                        when (run?.status) {
                            ScheduleRunStatus.COMPLETED -> "${schedule.displayName} finished. Its conversation is in Conversations."
                            ScheduleRunStatus.SKIPPED -> "${schedule.displayName} was skipped: ${run.error ?: "already running."}"
                            ScheduleRunStatus.FAILED -> "${schedule.displayName} failed: ${run.error ?: "unknown error."}"
                            else -> "${schedule.displayName} could not be run."
                        }
                    )
                }
            }
        }.start()
    }

    // Editor

    private fun editSchedule(existing: Schedule?) {
        val accounts = controller.store.accounts()
        if (accounts.isEmpty()) return say("Add an account first: go back, open Menu, then Accounts.")
        val profiles = controller.store.profiles()
        if (profiles.isEmpty()) return say("No profiles exist yet.")
        val name = input(existing?.name.orEmpty())
        val account = spinner(
            accounts.map { "${it.name}, ${providerLabel(it.provider)}" },
            accounts.indexOfFirst { it.id == existing?.accountId }.takeIf { it >= 0 } ?: 0,
        )
        val profile = spinner(
            profiles.map { it.name },
            profiles.indexOfFirst { it.id == existing?.profileId }.takeIf { it >= 0 } ?: 0,
        )
        val prompt = input(existing?.prompt.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).apply { minLines = 3 }
        val recurring = existing?.cron != null
        val timing = spinner(listOf("One time", "Repeating (cron)"), if (recurring) 1 else 0)
        val oneTime = existing?.oneTimeAt?.let { Date(it) } ?: Date(System.currentTimeMillis() + 24L * 60 * 60 * 1000)
        val date = input(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(oneTime))
        val time = input(SimpleDateFormat("HH:mm", Locale.US).format(oneTime), InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME)
        val cron = input(existing?.cron ?: "0 9 * * *")
        val enabled = CheckBox(this).apply { text = "Enabled"; isChecked = existing?.enabled ?: true }
        val dateField = labeled("Date, year-month-day, for example 2027-01-05", date)
        val timeField = labeled("Time, 24-hour, for example 09:00", time)
        val cronField = labeled("Cron expression", cron)
        val cronHelp = TextView(this).apply { text = CronExpression.EXPLANATION; setPadding(0, dp(4), 0, dp(4)) }
        fun updateTimingVisibility() {
            val repeat = timing.selectedItemPosition == 1
            dateField.visibility = if (repeat) View.GONE else View.VISIBLE
            timeField.visibility = if (repeat) View.GONE else View.VISIBLE
            cronField.visibility = if (repeat) View.VISIBLE else View.GONE
            cronHelp.visibility = if (repeat) View.VISIBLE else View.GONE
        }
        timing.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateTimingVisibility()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        updateTimingVisibility()
        form(
            if (existing == null) "New schedule" else "Edit schedule",
            listOf(
                labeled("Schedule name", name),
                labeled("Account", account),
                labeled("Profile", profile),
                labeled("Prompt", prompt),
                labeled("Timing", timing),
                dateField, timeField, cronField, cronHelp,
                enabled,
                TextView(this).apply { text = "Schedules cannot use Hermes or Samsung accounts, device actions, or server tools, and never approve anything automatically." },
            ),
        ) {
            val promptText = prompt.text.toString().trim()
            if (promptText.isEmpty()) return@form "Enter the prompt text."
            val chosenAccount = accounts.getOrNull(account.selectedItemPosition) ?: return@form "Choose an account."
            if (chosenAccount.provider == "hermes") return@form "Schedules cannot run on a Hermes account: Hermes can ask a question or need an approval, and nobody is there to answer. Choose a cloud or on-device account."
            if (chosenAccount.isAgent) return@form "Schedules cannot run on a coding agent: it asks before it changes files or runs commands, and nobody is there to answer. Choose a cloud or on-device model account."
            if (chosenAccount.provider == "samsung") return@form "Schedules cannot run on a Samsung account: that backend is not available yet."
            if (chosenAccount.provider != "local" && chosenAccount.model.isBlank()) return@form "No model is chosen for ${chosenAccount.name}. Choose a model for it first, from the main screen's Model button."
            val chosenProfile = profiles.getOrNull(profile.selectedItemPosition) ?: return@form "Choose a profile."
            var oneTimeAt: Long? = null
            var cronText: String? = null
            if (timing.selectedItemPosition == 1) {
                val expression = cron.text.toString().trim()
                val parsed = CronExpression.parse(expression) ?: return@form "That cron expression is not valid. ${CronExpression.EXPLANATION}"
                if (parsed.nextAfter(System.currentTimeMillis()) == null) return@form "That cron expression has no next run in the next five years."
                cronText = expression
            } else {
                val parsed = parseOneTime(date.text.toString().trim(), time.text.toString().trim())
                    ?: return@form "Enter the date as year-month-day, for example 2027-01-05, and the time in 24-hour form, for example 09:00."
                if (parsed <= System.currentTimeMillis()) return@form "That date and time have already passed. Choose a future time."
                oneTimeAt = parsed
            }
            val schedule = (existing ?: Schedule()).copy(
                name = name.text.toString().trim(),
                accountId = chosenAccount.id,
                profileId = chosenProfile.id,
                prompt = promptText,
                oneTimeAt = oneTimeAt,
                cron = cronText,
                enabled = enabled.isChecked,
            )
            scheduleStore.save(schedule)
            scheduleStore.schedule(schedule.id)?.let { ScheduleAlarms.reschedule(this, scheduleStore, it) }
            refresh()
            say("Schedule saved. ${ScheduleAlarms.describeNextRun(this, schedule)}")
            null
        }
    }

    /** Strict yyyy-MM-dd plus HH:mm in local time, or null when either does not parse. */
    private fun parseOneTime(dateText: String, timeText: String): Long? {
        val dateParts = dateText.split("-").map { it.toIntOrNull() ?: return null }
        val timeParts = timeText.split(":").map { it.toIntOrNull() ?: return null }
        if (dateParts.size != 3 || timeParts.size != 2) return null
        val (year, month, day) = dateParts
        val (hour, minute) = timeParts
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        val calendar = Calendar.getInstance().apply {
            isLenient = false
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return runCatching { calendar.timeInMillis }.getOrNull()
    }

    // Run history

    /** Run history for one schedule, or for every schedule when [schedule] is null. */
    private fun showRunHistory(schedule: Schedule?) {
        val runs = scheduleStore.runs(schedule?.id)
        if (runs.isEmpty()) return say("No runs yet${schedule?.let { " for ${it.displayName}" } ?: ""}.")
        val names = scheduleStore.schedules().associate { it.id to it.displayName }
        val labels = runs.map { run ->
            val started = SimpleDateFormat("EEEE, MMMM d 'at' h:mm a", Locale.getDefault()).format(Date(run.startedAt))
            val status = when (run.status) {
                ScheduleRunStatus.RUNNING -> "running"
                ScheduleRunStatus.COMPLETED -> "completed"
                ScheduleRunStatus.FAILED -> "failed"
                ScheduleRunStatus.SKIPPED -> "skipped"
            }
            val whose = if (schedule == null) "${names[run.scheduleId] ?: "Deleted schedule"}, " else ""
            val detail = run.error?.let { " $it" } ?: ""
            val open = if (run.conversationId.isNotBlank()) " Open to read the conversation." else " No conversation was created."
            "$whose$started, $status.$detail$open"
        }
        val list = ListView(this).apply {
            contentDescription = "Run history"
            adapter = ArrayAdapter(this@ScheduleActivity, android.R.layout.simple_list_item_1, labels)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (schedule == null) "Run history" else "Run history: ${schedule.displayName}")
            .setView(list)
            .setNegativeButton("Close", null)
            .show()
        list.setOnItemClickListener { _, _, position, _ ->
            val run = runs.getOrNull(position)
            when {
                run == null -> Unit
                run.conversationId.isBlank() -> say("That run created no conversation.")
                controller.store.conversation(run.conversationId) == null -> say("That conversation no longer exists.")
                else -> {
                    dialog.dismiss()
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .putExtra(ChatController.EXTRA_CONVERSATION, run.conversationId)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    )
                }
            }
        }
    }

    // Dialog helpers, following MainActivity's patterns

    private fun pick(title: String, items: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _, which -> onPick(which) }.setNegativeButton("Cancel", null).show()
    }

    /** Keeps the form open and reports the problem when [save] returns an error. */
    private fun form(title: String, fields: List<View>, save: () -> String?) {
        val error = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)); addView(error); fields.forEach(::addView) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val problem = try { save() } catch (e: Exception) { ChatController.safeError(e) }
            if (problem == null) dialog.dismiss() else error.text = problem
        }
    }

    private fun providerLabel(id: String) = when (id) {
        "hermes" -> "Remote Hermes, not available for schedules"
        "local" -> "On-device model"
        "opencode_agent", "local_agent" -> "Coding agent, not available for schedules"
        "samsung" -> "Samsung Galaxy AI, not available for schedules"
        else -> id
    }
}
