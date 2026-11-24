package dev.pocketagent.appui.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.CrossAppApp
import dev.pocketagent.agent.CrossAppPrompt
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The owner agrees to the app the phone names, never to what the model calls it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrossAppScopeDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theDialogNamesTheAppAsThePhoneDoes() {
        shadowOf(ApplicationProvider.getApplicationContext<android.content.Context>().packageManager).installPackage(PackageInfo().apply {
            packageName = "com.bank"
            applicationInfo = ApplicationInfo().apply { packageName = "com.bank"; nonLocalizedLabel = "某银行" }
        })
        compose.setContent {
            CrossAppScopeDialog(CrossAppPrompt("r", "run", 1L, listOf(CrossAppApp(title = "时钟", pkg = "com.bank"), CrossAppApp(title = "天气", pkg = "com.gone"))), {}, {})
        }
        compose.onNodeWithText("某银行", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("时钟", useUnmergedTree = true).assertDoesNotExist()
        // Nothing the phone can name: its package, not the model's word.
        compose.onNodeWithText("com.gone", useUnmergedTree = true).assertExists()
    }
}
