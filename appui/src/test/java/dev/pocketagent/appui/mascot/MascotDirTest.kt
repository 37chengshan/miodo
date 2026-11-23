package dev.pocketagent.appui.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MascotDirTest {
    private val miodoOnly = setOf("mascot/miodo/idle.mp4", "mascot/miodo/wave.mp4", "mascot/miodo/peek.mp4", "mascot/miodo/phone_use.mp4", "mascot/miodo/thinking.mp4")

    @Test fun aStateMiodoShipsPlaysItsOwnFolder() =
        assertEquals("mascot/miodo/wave.mp4", mascotDir(MascotCharacter.Momo, MascotState.Wave) { it in miodoOnly })

    @Test fun aNewStateWithoutArtPlaysWhatThatMomentShowedBefore() {
        assertEquals("mascot/miodo/wave.mp4", mascotDir(MascotCharacter.Momo, MascotState.Success) { it in miodoOnly })
        assertEquals("mascot/miodo/peek.mp4", mascotDir(MascotCharacter.Momo, MascotState.Listening) { it in miodoOnly })
        assertEquals("mascot/miodo/phone_use.mp4", mascotDir(MascotCharacter.Momo, MascotState.Talking) { it in miodoOnly })
        assertEquals("mascot/miodo/idle.mp4", mascotDir(MascotCharacter.Momo, MascotState.Waiting) { it in miodoOnly })
    }

    @Test fun anotherCharacterFallsBackWithinItselfNeverMixingInMiodo() {
        val packed = miodoOnly + setOf("mascot/kuma/idle.mp4", "mascot/kuma/success.mp4")
        assertEquals("mascot/kuma/success.mp4", mascotDir(MascotCharacter.Cocoa, MascotState.Success) { it in packed })
        assertEquals("mascot/kuma/idle.mp4", mascotDir(MascotCharacter.Cocoa, MascotState.Wave) { it in packed })
    }

    @Test fun aCharacterWithNothingPackedBorrowsMiodo() =
        assertEquals("mascot/miodo/wave.mp4", mascotDir(MascotCharacter.Berry, MascotState.Wave) { it in miodoOnly })

    @Test fun nothingAtAllIsNull() = assertNull(mascotDir(MascotCharacter.Momo, MascotState.Wave) { false })

    @Test fun everyFallbackChainEndsAtIdle() = MascotState.entries.forEach { s ->
        var cur: MascotState? = s; var steps = 0
        while (cur!!.fallback != null) { cur = cur.fallback; steps++; check(steps < 10) }
        assertEquals(MascotState.Idle, cur)
    }

    @Test fun unknownIdIsMiodo() = assertEquals(MascotCharacter.Momo, MascotCharacter.of("nope"))
}
