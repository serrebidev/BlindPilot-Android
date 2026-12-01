package org.blindpilot.android

import android.app.UiAutomation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationGroupsTest {
    @Test fun groupsAreAvailableThroughAccessibilityActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val controller = ChatController.get(instrumentation.targetContext)
        val suffix = SystemClock.uptimeMillis()
        val title = "Group test $suffix"
        val group = "Test group $suffix"
        val chat = controller.store.newConversation(title, "", "")
        val previousFilter = controller.preferences.getString("conversation_group_filter", null)
        controller.preferences.edit().remove("conversation_group_filter").commit()

        fun find(description: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (predicate(node)) return node
                return (0 until node.childCount).firstNotNullOfOrNull { index -> node.getChild(index)?.let(::visit) }
            }
            repeat(40) {
                automation.rootInActiveWindow?.let(::visit)?.let { return it }
                SystemClock.sleep(125)
            }
            error("Expected accessibility node was unavailable: $description")
        }

        fun click(text: String) {
            val node = find(text) { it.text?.toString().equals(text, ignoreCase = true) }
            assertTrue("Could not activate $text", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }

        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                click("Conversations")
                val row = find("conversation row") { it.text?.toString() == title }
                val groupsAction = row.actionList.first { it.label?.toString() == "Groups" }
                assertTrue(row.performAction(groupsAction.id))
                click("New group")
                val field = find("group name field") { it.isEditable }
                @Suppress("DEPRECATION")
                val label = field.labeledBy
                assertEquals("Group name", label?.text?.toString())
                val text = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, group) }
                assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text))
                click("Save")
                assertNotNull(find("group membership in row") { it.text?.toString() == "$title, groups: $group" })
                click("Show: All conversations")
                click("Group: $group")
                assertNotNull(find("conversation count") { it.text?.toString() == "Conversations (1)" })
                assertNotNull(find("grouped conversation") { it.text?.toString() == "$title, groups: $group" })
            }
        } finally {
            controller.store.deleteConversation(chat)
            controller.preferences.edit().putString("conversation_group_filter", previousFilter).commit()
        }
    }
}
