package dev.pocketagent.appui.gate

import dev.pocketagent.appui.ui.HomeMotion
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tt 11-28: the chat bar's character is the 72 dp picture with its glass name capsule, as on the build tt
 * accepted on the phone. d584cd0f shrank it to 44 dp and dropped the capsule; these pin both so it cannot recur.
 */
class TopBarPinTest {
    private val bar = File("src/main/java/dev/pocketagent/appui/ui/ChatTopBar.kt").readText()

    @Test fun theBarPictureIs72dp() = assertEquals(72f, HomeMotion.avatar.value)

    @Test fun theNameCapsuleSitsUnderThePicture() {
        assertTrue("the name capsule shows the agent's name", bar.contains("agentName()"))
        assertTrue("the capsule is liquid glass", bar.contains(".liquidGlass(backdrop, RoundedCornerShape(50)"))
    }

    @Test fun theBarHasNoVeilOverTheChat() =
        assertTrue("the chat shows through the clear glass bar", !bar.contains("Brush.verticalGradient"))
}
