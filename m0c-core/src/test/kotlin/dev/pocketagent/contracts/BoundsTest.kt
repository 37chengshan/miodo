package dev.pocketagent.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BoundsTest {
    @Test
    fun `a rectangle turned inside out is no rectangle`() {
        assertNull(Bounds.orNull(0, 2400, 1080, 2200))
        assertNull(Bounds.orNull(500, 0, 400, 10))
    }

    @Test
    fun `an empty or ordinary rectangle is kept`() {
        assertEquals(Bounds(0, 5, 0, 5), Bounds.orNull(0, 5, 0, 5))
        assertEquals(Bounds(1, 2, 3, 4), Bounds.orNull(1, 2, 3, 4))
    }

    @Test
    fun `the contract itself still refuses one`() {
        assertThrows<IllegalArgumentException> { Bounds(0, 2400, 1080, 2200) }
    }
}
