package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.files.FolderGrant
import dev.pocketagent.agent.files.FolderGrants
import dev.pocketagent.appui.R
import dev.pocketagent.appui.folders.FolderHolder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F8-FILE: the granted-folder page.
 *
 * What is asserted is what the owner can see and do: the entry exists under Settings, the page names the folders the
 * sandbox really has (read through the same store the model's tools use), revoking is a tap on the row, and a phone
 * with no folder granted says so instead of showing an empty card.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class FoldersPageGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() {
        gate.close()
        FolderHolder.reset()
    }

    private fun s(id: Int) = gate.context.getString(id)
    private fun shows(id: Int) = shows(s(id))
    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** A grant store with no platform behind it: this test is about the page, not about SAF. */
    private class TestGrants(var rows: List<FolderGrant>) : FolderGrants {
        var revoked = mutableListOf<String>()
        override fun grants(): List<FolderGrant> = rows
        override fun authorize(uri: String) {
            rows = rows + FolderGrant("/folders/new", uri, writable = true, available = true, uri = uri)
        }

        override fun revoke(uri: String) {
            revoked += uri
            rows = rows.filterNot { it.uri == uri }
        }
    }

    private fun install(grants: FolderGrants) {
        // The page reads FolderHolder.grants; a test replaces the holder's host with one over this store.
        FolderHolder.installForTest(grants)
    }

    @Test
    fun theSettingsPageHasTheEntry() {
        install(TestGrants(emptyList()))
        gate.launch("skipWelcome" to true, "page" to "settings")
        assertTrue("the entry is on the main settings list", shows(R.string.settings_folders))
    }

    @Test
    fun withNoFolderThePageSaysSoRatherThanShowingAnEmptyCard() {
        install(TestGrants(emptyList()))
        gate.launch("skipWelcome" to true, "page" to "folders")
        assertTrue(shows(R.string.folders_empty))
        assertTrue("the way to add one is offered", shows(R.string.folders_add))
    }

    @Test
    fun aGrantedFolderIsNamedOnThePage() {
        install(TestGrants(listOf(FolderGrant("/folders/notes", "Notes", writable = true, available = true, uri = "u1"))))
        gate.launch("skipWelcome" to true, "page" to "folders")
        assertTrue("the folder's own name", shows("Notes"))
        assertTrue("and what it may be used for", shows(R.string.folders_writable))
    }

    @Test
    fun revokingAFolderTakesItOffThePage() {
        val grants = TestGrants(listOf(FolderGrant("/folders/notes", "Notes", writable = true, available = true, uri = "u1")))
        install(grants)
        gate.launch("skipWelcome" to true, "page" to "folders")
        compose.onNode(hasClickAction() and hasText(s(R.string.folders_revoke))).performClick()
        gate.settle()
        assertEquals("nothing is revoked before the owner confirms", emptyList<String>(), grants.revoked)
        compose.onAllNodes(hasClickAction() and hasText(s(R.string.folders_revoke))).onLast().performClick()
        gate.settle()
        assertEquals(listOf("u1"), grants.revoked)
        assertTrue("the row is gone", !shows("Notes"))
    }

    @Test
    fun aFolderThatStoppedExistingSaysSo() {
        install(TestGrants(listOf(FolderGrant("/folders/notes", "Notes", writable = false, available = false, uri = "u1"))))
        gate.launch("skipWelcome" to true, "page" to "folders")
        assertTrue(shows(R.string.folders_row_unavailable))
    }

    @Test
    fun withNoHostAtAllThePageSaysItIsUnavailable() {
        FolderHolder.reset()
        gate.launch("skipWelcome" to true, "page" to "folders")
        assertTrue(shows(R.string.folders_unavailable))
    }

    @Test
    fun thePageHasBothLanguages() {
        // The page's own copy is new, so the rule the rest of the app follows has to hold for it too: every string the
        // page shows exists in both languages and is not the same sentence in one of them.
        fun contextFor(tag: String) = gate.context.createConfigurationContext(
            android.content.res.Configuration(gate.context.resources.configuration).apply {
                setLocale(java.util.Locale.forLanguageTag(tag))
            },
        )
        val zh = contextFor("zh")
        val en = contextFor("en")
        val names = gate.context.resources.let { r -> listOf(
            R.string.settings_folders, R.string.folders_none, R.string.folders_empty, R.string.folders_footer,
            R.string.folders_add, R.string.folders_add_footer, R.string.folders_writable, R.string.folders_read_only,
            R.string.folders_row_unavailable, R.string.folders_revoke, R.string.folders_unavailable, R.string.folders_error,
        ).associateWith { r.getResourceEntryName(it) } }
        for (id in listOf(
            R.string.settings_folders, R.string.folders_none, R.string.folders_empty, R.string.folders_footer,
            R.string.folders_add, R.string.folders_add_footer, R.string.folders_writable, R.string.folders_read_only,
            R.string.folders_row_unavailable, R.string.folders_revoke, R.string.folders_unavailable, R.string.folders_error,
        )) {
            val name = names.getValue(id)
            assertTrue("$name: zh is blank", zh.getString(id).isNotBlank())
            assertTrue("$name: en is blank", en.getString(id).isNotBlank())
            assertTrue("$name is not translated", zh.getString(id) != en.getString(id))
        }
    }

    @Test
    fun thePickerIntentIsTheSystemFolderPicker() {
        // The one thing that must never change: a grant is made by the system picker, never by a path this app writes.
        assertEquals(
            android.content.Intent.ACTION_OPEN_DOCUMENT_TREE,
            dev.pocketagent.appui.ui.folderPickerIntent().action,
        )
        assertTrue(
            "and it asks for a persisted read-write grant",
            dev.pocketagent.appui.ui.folderPickerIntent().flags and android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0,
        )
    }
}
