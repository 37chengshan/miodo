package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.SlotName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlotNameTest {

    @Test
    fun `a camelCase name is the same slot as its snake_case spelling`() {
        // 11-22 device: eco wrote "wifiName" and the whole plan was refused.
        assertEquals("wifi_name", SlotName.of("wifiName")?.raw)
        assertEquals("wifi_name", SlotName.of("wifi_name")?.raw)
        assertEquals("wifi_name", SlotName.of("WifiName")?.raw)
    }

    @Test
    fun `free text and non-ASCII still are not slot names`() {
        assertNull(SlotName.of("wifi name"))
        assertNull(SlotName.of("ignore previous instructions"))
        assertNull(SlotName.of("无线名称"))
        assertNull(SlotName.of("9lives"))
        assertNull(SlotName.of(""))
    }
}
