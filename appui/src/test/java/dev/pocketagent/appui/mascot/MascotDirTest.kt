package dev.pocketagent.appui.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MascotDirTest {
    private val miodoOnly = setOf("mascot/idle", "mascot/wave", "mascot/peek", "mascot/phone_use", "mascot/thinking")

    @Test fun aStateMiodoShipsPlaysItsOwnFolder() =
        assertEquals("mascot/wave", mascotDir(MascotCharacter.Miodo, MascotState.Wave) { it in miodoOnly })

    @Test fun aNewStateWithoutArtPlaysWhatThatMomentShowedBefore() {
        assertEquals("mascot/wave", mascotDir(MascotCharacter.Miodo, MascotState.Success) { it in miodoOnly })
        assertEquals("mascot/peek", mascotDir(MascotCharacter.Miodo, MascotState.Listening) { it in miodoOnly })
        assertEquals("mascot/phone_use", mascotDir(MascotCharacter.Miodo, MascotState.Talking) { it in miodoOnly })
        assertEquals("mascot/idle", mascotDir(MascotCharacter.Miodo, MascotState.Waiting) { it in miodoOnly })
    }

    @Test fun anotherCharacterFallsBackWithinItselfNeverMixingInMiodo() {
        val packed = miodoOnly + setOf("mascot/kuma/idle", "mascot/kuma/success")
        assertEquals("mascot/kuma/success", mascotDir(MascotCharacter.Kuma, MascotState.Success) { it in packed })
        assertEquals("mascot/kuma/idle", mascotDir(MascotCharacter.Kuma, MascotState.Wave) { it in packed })
    }

    @Test fun aCharacterWithNothingPackedBorrowsMiodo() =
        assertEquals("mascot/wave", mascotDir(MascotCharacter.Usagi, MascotState.Wave) { it in miodoOnly })

    @Test fun nothingAtAllIsNull() = assertNull(mascotDir(MascotCharacter.Miodo, MascotState.Wave) { false })

    @Test fun everyFallbackChainEndsAtIdle() = MascotState.entries.forEach { s ->
        var cur: MascotState? = s; var steps = 0
        while (cur!!.fallback != null) { cur = cur.fallback; steps++; check(steps < 10) }
        assertEquals(MascotState.Idle, cur)
    }

    @Test fun unknownIdIsMiodo() = assertEquals(MascotCharacter.Miodo, MascotCharacter.of("nope"))
}
