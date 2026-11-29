package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Closeout review 11-28: a typed key must not survive into saved state; long read-aloud text is cut; tables fit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloseoutFixesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aSecretFieldIsNotRestoredFromSavedState() {
        val tester = StateRestorationTester(compose)
        var secret = ""
        var plain = ""
        tester.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                // The caller's own value is not saveable either, as on the model pages (plain remember).
                var s by androidx.compose.runtime.remember { mutableStateOf("") }
                var p by rememberSaveable { mutableStateOf("") }
                secret = s; plain = p
                androidx.compose.foundation.layout.Column {
                    SoftField(s, { s = it }, Modifier.testTag("secret"), textStyle = TextStyle(), secret = true)
                    SoftField(p, { p = it }, Modifier.testTag("plain"), textStyle = TextStyle())
                }
            }
        }
        compose.onNodeWithTag("secret").performTextInput("sk-marker-not-real")
        compose.onNodeWithTag("plain").performTextInput("hello")
        compose.waitForIdle()
        assertEquals("sk-marker-not-real", secret)
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("the key is gone after recreation", "", secret)
        assertEquals("an ordinary field still survives", "hello", plain)
    }

    @Test fun todayCountsEachMessageOnceWhateverItsAttempts() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val book = dev.pocketagent.agent.usage.UsageBook.shared(java.io.File(ctx.filesDir, "usage/usage.json"))
        fun rec(request: String?, run: String?, attempt: String) = book.record(
            dev.pocketagent.agent.usage.UsageWho(runId = run, accountId = "a", model = "m", role = "main", attemptId = attempt, requestId = request),
            dev.pocketagent.agent.usage.UsageCost(inputTokens = 100, outputTokens = 10, calls = 1),
        )
        rec("req-1", "", "no-run/planner/p-1/1") // a 429
        rec("req-1", "", "no-run/planner/p-2/1") // the retry that answered
        rec("req-1", "run-7", "run-7/1/1") // the task that message started
        rec("req-2", "", "no-run/planner/p-3/1") // a second, independent chat
        rec(null, null, "probe/1") // a connection test is not a request
        assertEquals(2, todayNumbers(ctx).first)
        assertEquals(550, todayNumbers(ctx).second)
    }

    @Test fun longReadAloudIsCutAtSentenceEnds() {
        val text = "第一句话。".repeat(300)
        val parts = ReadAloud.chunks(text, 400)
        assertTrue(parts.all { it.length <= 400 })
        assertEquals(text, parts.joinToString(""))
        assertTrue("cut after a full stop", parts.dropLast(1).all { it.endsWith("。") })
        assertEquals(listOf("short"), ReadAloud.chunks("short", 400))
    }

    @Test fun tableColumnsFitByCappingTheWidest() {
        val fitted = fitColumns(listOf(80.dp, 240.dp, 240.dp), 360.dp)
        assertEquals(80.dp, fitted[0])
        assertTrue(fitted.fold(0.dp) { a, w -> a + w } <= 360.dp + 1.dp)
        assertEquals(listOf(80.dp, 100.dp), fitColumns(listOf(80.dp, 100.dp), 360.dp))
        assertEquals("never below the floor; it scrolls instead", listOf(96.dp, 96.dp, 96.dp, 96.dp, 96.dp), fitColumns(List(5) { 200.dp }, 300.dp))
    }

    @Test fun tableColumnNeverSplitsAWord() {
        // Device walk 11-28: "Temperament" in a 115dp column was capped to ~100dp and broke as "Temperamen / t".
        val fitted = fitColumns(listOf(115.dp, 200.dp, 200.dp), 330.dp, wordFloors = listOf(115.dp, 90.dp, 100.dp))
        assertEquals(115.dp, fitted[0])
        assertTrue(fitted[1] >= 96.dp && fitted[2] >= 100.dp)
        assertTrue(fitted.fold(0.dp) { a, w -> a + w } <= 330.dp + 1.dp)
        assertEquals("a word wider than the floor holds even when the table must scroll", listOf(130.dp, 96.dp),
            fitColumns(listOf(130.dp, 200.dp), 150.dp, wordFloors = listOf(130.dp, 60.dp)))
        assertEquals(listOf("Temperament", "猫", "狗", "x2", "hello.world/", "a", "map", "、", "filter"), unbreakable("Temperament 猫狗 x2  hello.world/a map、filter"))
    }
}
