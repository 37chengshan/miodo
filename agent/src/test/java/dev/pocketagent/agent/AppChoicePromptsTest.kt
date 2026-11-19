package dev.pocketagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MB-S4: the planner no longer plans one hard-coded app, it chooses the app and then the loop works it.
 *
 * What changed is a *permission*, not a promise: the old prompt said "you can only plan tasks in M0 Inbox"
 * and told the model to put a different package in `pkg` anyway — an instruction nobody could satisfy. The
 * new one names the app the owner asked for as the thing to open, and the loop does the rest.
 */
class AppChoicePromptsTest {

    private val languages = listOf("zh", "en")

    @Test
    fun thePromptAsksWhichAppToOpenInsteadOfForbiddingOthers() {
        for (language in languages) {
            val prompt = ModelPrompts.plannerSystem(language)
            assertFalse(
                "$language still forbids every app but M0 Inbox",
                prompt.contains("你只能规划这些 App") || prompt.contains("You can only plan tasks in these apps"),
            )
            assertFalse(
                "$language still tells the model off for naming another app",
                prompt.contains("不要改写成 M0 Inbox") || prompt.contains("do not pretend it is M0 Inbox"),
            )
        }
    }

    @Test
    fun thePlanStillNamesTheAppAndItsPackage() {
        // The loop needs the package to open and the title to show; losing either breaks the hand-off from
        // planning to acting, whatever the app is.
        for (language in languages) {
            val prompt = ModelPrompts.plannerSystem(language)
            for (field in listOf("app", "pkg")) {
                assertTrue("$language: the plan no longer carries \"$field\"", prompt.contains("\"$field\""))
            }
            assertTrue(
                "$language: the model is not told the package identifies the app",
                prompt.contains("包名") || prompt.contains("package name"),
            )
        }
    }

    @Test
    fun thePromptSaysTheLoopTakesOverAfterThePlan() {
        // S4 replaces the scripted plan: what the model produces is the *start* of the task, not a script it
        // must describe step by step. Saying so is what stops it inventing details it cannot see yet.
        for (language in languages) {
            val prompt = ModelPrompts.plannerSystem(language)
            assertTrue(
                "$language: the model is not told the steps are worked out on screen",
                prompt.contains("屏幕") || prompt.contains("on screen"),
            )
        }
    }

    @Test
    fun everyPlanFieldIsStillRequired() {
        for (language in languages) {
            val prompt = ModelPrompts.plannerSystem(language)
            for (field in listOf("title", "app", "pkg", "to", "body", "steps")) {
                assertTrue("$language prompt is missing \"$field\"", prompt.contains("\"$field\""))
            }
            assertTrue(prompt.startsWith("You plan one Android task."))
        }
    }

    @Test
    fun theRoleOfThePlanIsUnchangedForItsOwnSenders() {
        // The M0 Inbox task still needs `to` and `body`; a plan that does not send a message leaves them empty
        // rather than absent, so the JSON contract never changes shape by app.
        val prompt = ModelPrompts.plannerSystem("zh")
        assertTrue(prompt.contains("\"to\""))
        assertTrue(prompt.contains("\"body\""))
    }
}
