package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.assembly.toolDispatcher
import dev.pocketagent.agent.mika.capabilities.MikaCapability
import dev.pocketagent.agent.mika.capabilities.MikaCapabilityRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane C5: the capability registry must name tools the live dispatcher really knows; a prompt section that names a
 * tool no capability provides is the failure this catches.
 */
class MikaCapabilityRegistryTest {

    @Test
    fun everyStandardCapabilityResolvesToARealTool() {
        val index = toolDispatcher(MikaFolderFilesTest.SilentScreen()).index
        val registry = MikaCapabilityRegistry.STANDARD
        assertEquals("nothing is missing from the standard set", emptyList<String>(), registry.missingTools(index))
        assertTrue("the five lane capabilities are present", registry.entries.map { it.id }.toSet() == setOf("system", "folders", "browser", "attachments", "routines"))
        assertTrue("attachments and routines have no tool by design", registry.entries.filter { it.promptOnly }.map { it.id }.toSet() == setOf("attachments", "routines"))
    }

    @Test
    fun aClaimedButUnregisteredToolIsNamed() {
        val index = toolDispatcher(MikaFolderFilesTest.SilentScreen()).index
        val broken = MikaCapabilityRegistry(
            listOf(MikaCapability("broken", setOf("phone_tap", "not_a_tool"))),
        )
        assertEquals(listOf("broken:not_a_tool"), broken.missingTools(index))
        assertTrue("the real half resolves", broken.isBacked(MikaCapability("real", setOf("phone_tap")), index))
    }
}
