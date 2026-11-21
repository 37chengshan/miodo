package dev.pocketagent.m0c.care

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * W1d: the two switches are read where the decision is made, not once at start-up.
 *
 * The keep-awake switch is read on every lock acquisition and the mute switch on every app, so a value cached at
 * construction would mean "off" only applies after a restart — which to the owner looks like the switch not
 * working. The check is source-level because the properties are plain SharedPreferences reads: what can go wrong
 * here is *where* they are read from, and that is a fact about the tree.
 */
class CareSettingsTest {

    private val root = File("..").canonicalFile
    private fun file(path: String) = File(root, path)

    @Test
    fun theSwitchesLiveInAStandaloneObject() {
        // Not only members of the care facade: the session reads the keep-awake switch on a path that runs before
        // (and without) the facade being installed.
        val care = file("m0c-lib/src/main/java/dev/pocketagent/m0c/care/DeviceCare.kt").readText()
        assertEquals("one definition", 1, Regex("""class CareSettings\(""").findAll(care).count())
        val settings = Regex("""class CareSettings\(context: Context\) \{([\s\S]*?)\n\}""").find(care)?.groupValues?.get(1).orEmpty()
        val body = care.substringAfter("class CareSettings(").substringBefore("\n}\n\n/** What looking")
        for (key in listOf("mute_task_app", "keep_awake")) {
            assertEquals("$key is a default-on switch", 1, Regex(key).findAll(body).count())
        }
        // And the session must not go through the facade for it.
        val session = file("agent/src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertEquals(
            "the lock path reads the standalone settings",
            1,
            Regex("""CareSettings\(context\)\.keepAwakeEnabled""").findAll(session).count(),
        )
    }

    @Test
    fun bothSwitchesDefaultToOn() {
        // A task that beeps and a screen that goes dark are both silent failures; the safe default is on for both.
        val care = file("m0c-lib/src/main/java/dev/pocketagent/m0c/care/DeviceCare.kt").readText()
        val body = care.substringAfter("class CareSettings(").substringBefore("\n}\n\n/** What looking")
        assertEquals("mute defaults on", 1, Regex("""getBoolean\(MUTE_KEY, true\)""").findAll(body).count())
        assertEquals("keep-awake defaults on", 1, Regex("""getBoolean\(KEEP_AWAKE_KEY, true\)""").findAll(body).count())
    }
}
