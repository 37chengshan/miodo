package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.voice.CallAudioRoute
import dev.pocketagent.appui.voice.MicOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class AsciiVoiceV2Test {
    @get:Rule val compose = createComposeRule()
    private val ctx: android.content.Context = androidx.test.core.app.ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Shaders.enabled = false
        MicOwner.shared.clear()
    }

    @After
    fun tearDown() {
        MicOwner.shared.clear()
    }

    @Test
    fun scrambleDecoderPreservesPrefixAndConvergesCleanlyToFinalText() {
        val raw = "Remind me to call Maya"
        val mid = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 10, // "Remind me "
            revealProgress = 0.25f,
            tickSeed = 7,
            primaryColor = Color.White,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw.length, mid.length)
        assertTrue("settled prefix never scrambles", mid.text.startsWith("Remind me "))

        val settled = AsciiScrambleDecoder.buildDecodedAnnotatedString(
            rawText = raw,
            settledPrefixLen = 10,
            revealProgress = 1.0f,
            tickSeed = 7,
            primaryColor = Color.White,
            scrambleColor = Color.Gray,
        )
        assertEquals(raw, settled.text)
    }

    @Test
    fun mountainEnvelopePeaksNearCenterAndFadesAtSkirts() {
        val center = AsciiScrambleDecoder.mountainEnvelope(u = 0f, energy = 0.85f, phaseRad = 1.0f)
        val edge = AsciiScrambleDecoder.mountainEnvelope(u = 0.98f, energy = 0.85f, phaseRad = 1.0f)
        assertTrue("center ($center) should stand well above outer skirt ($edge)", center > 0.45f && edge < 0.05f)
    }

    @Test
    fun listeningStageSamplesTheUpdatedLevelWithoutRestarting() {
        var amplitude by mutableStateOf(0.08f)
        var sampled = -1f
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val frameLevel = amplitude
            CompositionLocalProvider(LocalTint provides Tint(true)) {
                AsciiVoiceStage(
                    mode = AsciiStageMode.Listening,
                    level = { frameLevel.also { sampled = it } },
                    text = "",
                    placeholder = "",
                    statusBadge = {},
                    trailingAction = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(160)
        compose.runOnIdle {
            assertEquals(0.08f, sampled, 0.001f)
            amplitude = 0.76f
        }
        compose.mainClock.advanceTimeBy(160)
        compose.runOnIdle { assertEquals(0.76f, sampled, 0.001f) }
    }

    @Test
    fun asciiRecordingCardTransitionsFromListeningToThinkingAndMeetsTouchTargetRule() {
        var phase by mutableStateOf<BarPhase>(BarPhase.Recording(elapsedMs = 4_000L, level = 0.65f))
        var stopped = 0
        var deleted = 0
        compose.setContent {
            // The ASCII stage runs a 120 Hz ambient loop unless motion is reduced; Robolectric's Compose
            // idling strategy would wait forever for it. `LocalCovered` is the product's own hold signal.
            CompositionLocalProvider(LocalTint provides Tint(true), LocalCovered provides true) {
                AsciiRecordingCard(
                    phase = phase,
                    partialText = "Remind me to call Maya",
                    level = { 0.65f },
                    onDelete = { deleted++ },
                    onStop = { stopped++ },
                    onSend = {},
                    onSettings = {},
                )
            }
        }
        compose.onNodeWithTag("ascii_voice_live_text").assertExists()
        val smallTargets = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            val d = it.layoutInfo.density.density
            it.size.width / d < 47.5f || it.size.height / d < 47.5f
        }
        assertTrue("all clickable controls must be >= 48dp: $smallTargets", smallTargets.isEmpty())

        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_stop)).performClick()
        assertEquals(1, stopped)

        phase = BarPhase.Transcribing
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.voice_stage_thinking)).assertExists()
        compose.onNodeWithTag("ascii_voice_live_text").assertExists()

        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_close)).performClick()
        assertEquals(1, deleted)
    }

    @Test
    fun inlineVoiceCallCardRendersInsideComposerWithoutBreakingRestingComposer() {
        var callState by mutableStateOf<CallUi?>(null)
        var muted by mutableStateOf(false)
        var route by mutableStateOf(CallAudioRoute.Speaker)
        var ended = 0
        var bargedIn = 0

        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(true),
                LocalNames provides rememberNames(),
                LocalCovered provides true, // the stage's ambient loop never idles Robolectric otherwise
            ) {
                val binding = callState?.let { st ->
                    InlineVoiceCallBinding(
                        state = st,
                        level = { 0.5f },
                        muted = muted,
                        startedAtMs = 1_000L,
                        audioRoute = route,
                        availableRoutes = setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker),
                        onToggleMute = { muted = !muted },
                        onEnd = { ended++; callState = null },
                        onRetryOrResume = { callState = CallUi.Listening() },
                        onBargeIn = { bargedIn++; callState = CallUi.Listening() },
                        onSelectAudioRoute = { route = it },
                    )
                }
                Composer(
                    draft = "",
                    onDraft = {},
                    busy = false,
                    backdrop = rememberLayerBackdrop(),
                    attachments = emptyList(),
                    onAttach = {},
                    onRemove = {},
                    send = {},
                    stop = {},
                    talk = {},
                    onVoiceCall = { callState = CallUi.Listening("Book a quiet table") },
                    inlineCall = binding,
                )
            }
        }

        // Resting state: normal text field + mic + voice call button
        compose.onNode(hasSetTextAction()).assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.cd_voice_call)).performClick()
        compose.waitForIdle()

        // Active inline voice call (方案一): inline card replaces field in-place, shows live speech
        compose.onNodeWithTag("inline_voice_call_card").assertExists()
        compose.onNodeWithTag("ascii_voice_live_text").assertExists()

        // Transition to Speaking -> echo of what you said stays visible & barge-in works
        callState = CallUi.Speaking("Sure, checking tables by the river.")
        compose.waitForIdle()
        compose.onNodeWithText("“Book a quiet table”").assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.call_barge_in)).performClick()
        assertEquals(1, bargedIn)

        // Route cycling & mute & end all work with >= 48dp touch targets
        val smallTargets = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            val d = it.layoutInfo.density.density
            it.size.width / d < 47.5f || it.size.height / d < 47.5f
        }
        assertTrue("all inline call controls must be >= 48dp: $smallTargets", smallTargets.isEmpty())

        compose.onNodeWithContentDescription(ctx.getString(R.string.call_route_speaker)).performClick()
        compose.waitForIdle()
        assertEquals(CallAudioRoute.Earpiece, route)

        compose.onNodeWithContentDescription(ctx.getString(R.string.call_end)).performClick()
        compose.waitForIdle()
        assertEquals(1, ended)
        // Resting Composer immediately returns once call ends!
        compose.onNode(hasSetTextAction()).assertExists()
    }

    @Test
    fun asciiStageSupportsPixelVariantChineseTextAndIdleStopThinkingModes() {
        var mode by mutableStateOf(AsciiStageMode.Idle)
        var variant by mutableStateOf(VoiceWaveVariant.Ascii)
        var text by mutableStateOf("")
        var clicks = 0

        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(true), LocalCovered provides true) {
                AsciiVoiceStage(
                    mode = mode,
                    level = { 0.72f },
                    text = text,
                    placeholder = ctx.getString(R.string.voice_stage_idle),
                    statusBadge = {
                        if (mode != AsciiStageMode.Idle) {
                            VoiceStageBadge(
                                dotColor = VoiceStagePalette.BadgeDotLive,
                                text = if (mode == AsciiStageMode.Thinking) ctx.getString(R.string.voice_stage_thinking) else "0:03",
                                pulsing = true,
                            )
                        }
                    },
                    trailingAction = {
                        val btnMode = when (mode) {
                            AsciiStageMode.Idle -> VoiceMorphButtonMode.Mic
                            AsciiStageMode.Thinking -> VoiceMorphButtonMode.Thinking
                            else -> VoiceMorphButtonMode.Stop
                        }
                        VoiceStageMorphButton(
                            buttonMode = btnMode,
                            label = ctx.getString(R.string.voice_bar_stop),
                            onClick = { clicks++ },
                        )
                    },
                    variant = variant,
                )
            }
        }

        // Idle mode displays placeholder and tappable >= 48dp circular mic button
        compose.onNodeWithText(ctx.getString(R.string.voice_stage_idle)).assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_stop)).performClick()
        assertEquals(1, clicks)

        // Switch to Listening with Chinese transcript and Variant B (Pixel)
        mode = AsciiStageMode.Listening
        variant = VoiceWaveVariant.Pixel
        text = "帮我提醒明天上午给陈明打个电话"
        compose.waitForIdle()
        compose.onNodeWithTag("ascii_voice_live_text").assertExists()
        compose.onNodeWithText("0:03").assertExists()

        // Switch to Thinking -> keeps transcript and shows thinking badge
        mode = AsciiStageMode.Thinking
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.voice_stage_thinking)).assertExists()
        compose.onNodeWithTag("ascii_voice_live_text").assertExists()
    }

    @Test
    fun failedAsciiRecordingCardSettingsActionMeetsTouchTargetRule() {
        var openedSettings = 0
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(true), LocalCovered provides true) {
                AsciiRecordingCard(
                    phase = BarPhase.Failed(reason = ctx.getString(R.string.voice_bar_no_mic), needsSettings = true),
                    partialText = "",
                    level = { 0f },
                    onDelete = {},
                    onStop = {},
                    onSend = {},
                    onSettings = { openedSettings++ },
                )
            }
        }
        val smallTargets = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            val d = it.layoutInfo.density.density
            it.size.width / d < 47.5f || it.size.height / d < 47.5f
        }
        assertTrue("failed state pill & close buttons must be >= 48dp: $smallTargets", smallTargets.isEmpty())
        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_go_settings)).performClick()
        assertEquals(1, openedSettings)
    }

    @Test
    fun voiceUiStylePrefPersistsWaveVariant() {
        VoiceUiStylePref.setWaveVariant(ctx, VoiceWaveVariant.Pixel)
        assertEquals(VoiceWaveVariant.Pixel, VoiceUiStylePref.waveVariant(ctx))
        VoiceUiStylePref.setWaveVariant(ctx, VoiceWaveVariant.Ascii)
        assertEquals(VoiceWaveVariant.Ascii, VoiceUiStylePref.waveVariant(ctx))
    }
}
