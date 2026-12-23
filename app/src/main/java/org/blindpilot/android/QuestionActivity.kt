package org.blindpilot.android

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.*
import org.json.JSONArray

class QuestionActivity:Activity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        // The dialog variant must be set before the dialog below is built.
        AppTheme.apply(this,dialog=true)
        super.onCreate(savedInstanceState)
        val controller=ChatController.get(this)
        val question=controller.pending ?: run { finish();return }
        val builder=AlertDialog.Builder(this).setTitle(if(question.secret) "Private input needed" else "BlindPilot needs your answer")
        fun answer(value:String?) {
            finish()
            // Return to the target window before an approved action revalidates it.
            Handler(Looper.getMainLooper()).postDelayed({ question.answer(value) },700)
        }
        // A dialog with a message hides its item list, so the text and the choices share one view.
        val pad=(16*resources.displayMetrics.density).toInt()
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(pad,pad/2,pad,pad/2) }
        box.addView(TextView(this).apply { text=question.text;textSize=18f;setTextIsSelectable(true) })
        builder.setView(ScrollView(this).apply { addView(box) })
        if(question.choices.isNotEmpty() && !question.multiSelect) {
            question.choices.forEach { choice -> box.addView(Button(this).apply { text=choice;isAllCaps=false;setOnClickListener { answer(choice) } }) }
        } else if(question.multiSelect) {
            val selected=BooleanArray(question.choices.size)
            question.choices.forEachIndexed { which,choice -> box.addView(CheckBox(this).apply { text=choice;setOnCheckedChangeListener { _,checked -> selected[which]=checked } }) }
            builder.setPositiveButton("Submit") { _,_ -> answer(JSONArray(question.choices.filterIndexed { index,_ -> selected[index] }).toString()) }
        } else {
            val input=EditText(this).apply { contentDescription="Your answer";inputType=InputType.TYPE_CLASS_TEXT or if(question.secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_MULTI_LINE }
            box.addView(input)
            builder.setPositiveButton("Submit") { _,_ -> answer(input.text.toString()) }
        }
        builder.setNegativeButton("Cancel") { _,_ -> answer(null) }.setOnCancelListener { answer(null) }
        val dialog=builder.show()
        // Stopped, timed out or answered elsewhere: nothing is left to answer.
        val closed={ if(controller.pending!==question && !isFinishing) finish() }
        controller.listen(closed)
        unlisten={ controller.unlisten(closed);dialog.setOnCancelListener(null);dialog.dismiss() }
    }
    private var unlisten:()->Unit={}
    override fun onDestroy() {
        unlisten()
        super.onDestroy()
    }
}
