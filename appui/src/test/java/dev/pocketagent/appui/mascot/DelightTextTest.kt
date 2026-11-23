package dev.pocketagent.appui.mascot

import dev.pocketagent.appui.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** Only Momo is a cat: the meow and the purr follow the chosen look; every other line is shared. */
class DelightTextTest {
    @Test fun momoKeepsTheCatLines() {
        assertEquals(R.string.delight_meow, DelightText.Meow.resourceFor(MascotCharacter.Momo))
        assertEquals(R.string.delight_purr, DelightText.Purr.resourceFor(MascotCharacter.Momo))
    }

    @Test fun theOthersAnswerAsWhatTheyAre() {
        assertEquals(R.string.delight_meow_usagi, DelightText.Meow.resourceFor(MascotCharacter.Berry))
        assertEquals(R.string.delight_purr_kitsu, DelightText.Purr.resourceFor(MascotCharacter.Maple))
        assertEquals(R.string.delight_meow_kuma, DelightText.Meow.resourceFor(MascotCharacter.Cocoa))
    }

    @Test fun sharedLinesAreTheSameForEveryone() =
        MascotCharacter.entries.forEach { assertEquals(R.string.delight_goodnight, DelightText.Goodnight.resourceFor(it)) }
}
