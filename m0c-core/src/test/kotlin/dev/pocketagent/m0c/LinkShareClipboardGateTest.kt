package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.sysintent.IntentHandler
import dev.pocketagent.sysintent.IntentHandlerAnswer
import dev.pocketagent.sysintent.Refusal
import dev.pocketagent.sysintent.SystemIntent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * TOOLS-1124 follow-up §5, at the point where it matters: the engine.
 *
 * `LinkShareClipboardTest` proves the *policy* (all three need the owner, the schemes are a whitelist, there is no
 * clipboard read). This proves the engine acts on it — because a policy that is right and a gate that skips it is the
 * failure this whole directory exists to prevent.
 *
 * The two tests that carry the weight are the negative ones: a cancelled card, and a link whose browser is not the
 * system's, must leave nothing prepared and nothing dispatched.
 */
class LinkShareClipboardGateTest {

    private fun request(intent: SystemIntent, actionId: String = "act-intent") = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1,
        target = ActionTarget(
            ref = "",
            pkg = TARGET_PKG,
            windowId = 10,
            windowType = WindowType.APPLICATION,
            role = null,
            label = null,
        ),
        params = ActionParams.System(intent),
        deadline = 4_000_000_000_000L,
    )

    private fun world(name: String, answer: AuthResult = AuthResult.SUCCESS) = ScenarioWorld(name).apply {
        onAuth = { answer }
        onDispatch = { ActionResult(ActionStatus.COMPLETED, "intent") }
    }

    // ---- every one of the three asks first ---------------------------------------------------------------

    @Test
    fun eachOfTheThreeOpensTheApprovalCard() {
        listOf(
            "link" to SystemIntent.OpenLink("https://example.com"),
            "share" to SystemIntent.ShareText("com.tencent.mm", "hello"),
            "clipboard" to SystemIntent.WriteClipboard("hello"),
        ).forEach { (name, intent) ->
            var asked = 0
            val world = ScenarioWorld("asks-$name").apply {
                onAuth = { asked++; AuthResult.SUCCESS }
                onDispatch = { ActionResult(ActionStatus.COMPLETED, "intent") }
            }

            world.engine.submit(request(intent, "act-$name"))

            assertEquals(1, asked, "$name must ask the owner before anything is sent")
        }
    }

    // ---- and nothing is sent when they said no -----------------------------------------------------------

    @Test
    fun aCancelledCardDispatchesNothing() {
        listOf(
            "link" to SystemIntent.OpenLink("https://example.com"),
            "share" to SystemIntent.ShareText("com.tencent.mm", "hello"),
            "clipboard" to SystemIntent.WriteClipboard("hello"),
        ).forEach { (name, intent) ->
            val world = world("cancel-$name", AuthResult.CANCEL)

            world.engine.submit(request(intent, "act-$name"))

            assertTrue(world.inputBackend.prepared.isEmpty(), "$name must not even be prepared when refused")
            assertTrue(
                world.store.readAll().none { it.stage == Stage.DISPATCHED },
                "$name must not be dispatched: ${world.store.readAll().map { it.stage }}",
            )
        }
    }

    @Test
    fun aLinkToAThirdPartyBrowserNeverReachesTheDevice() {
        // The owner approved "open this page in the browser". If the only app that answers http is a store-installed
        // one, sending it there would be a different recipient from the one the card named.
        val world = ScenarioWorld("link-third-party")
            .withIntentHandler(IntentHandlerAnswer.Found(IntentHandler("com.example.browser", system = false)))
        world.onAuth = { AuthResult.SUCCESS }
        var dispatched = 0
        world.onDispatch = { dispatched++; ActionResult(ActionStatus.COMPLETED, "intent") }

        world.engine.submit(request(SystemIntent.OpenLink("https://example.com"), "act-link"))

        assertEquals(0, dispatched, "a third-party browser must not receive the link")
        assertTrue(world.inputBackend.prepared.isEmpty())
        assertTrue(world.store.readAll().none { it.stage == Stage.DISPATCHED })
    }

    // ---- refusals are decided before the card exists -----------------------------------------------------

    @Test
    fun aDangerousSchemeIsRefusedWithoutAskingAnybody() {
        // `intent:` can address any component, `file:` reads storage, `content:` pulls a provider. Refused before the
        // owner is even shown a card, because there is nothing to approve: the URL never becomes an intent.
        listOf(
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///sdcard/secret.txt",
            "content://com.android.contacts/data/1",
            "javascript:alert(1)",
        ).forEach { raw ->
            var asked = 0
            val world = ScenarioWorld("scheme-${raw.hashCode()}").apply {
                onAuth = { asked++; AuthResult.SUCCESS }
                onDispatch = { ActionResult(ActionStatus.COMPLETED, "intent") }
            }

            val result = world.engine.submit(request(SystemIntent.OpenLink(raw), "act-scheme"))

            assertEquals(0, asked, "$raw must not open a card")
            assertEquals(Refusal.InvalidExtras.wire, result.action.reason, "$raw must be refused for its scheme")
            assertTrue(world.inputBackend.prepared.isEmpty())
        }
    }

    @Test
    fun anEmptyShareIsRefusedWithoutAsking() {
        var asked = 0
        val world = ScenarioWorld("share-empty").apply {
            onAuth = { asked++; AuthResult.SUCCESS }
            onDispatch = { ActionResult(ActionStatus.COMPLETED, "intent") }
        }

        val result = world.engine.submit(request(SystemIntent.ShareText("com.tencent.mm", "   "), "act-share"))

        assertEquals(0, asked)
        assertEquals(Refusal.InvalidExtras.wire, result.action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty())
    }

    // ---- the card shows what is being confirmed ----------------------------------------------------------

    @Test
    fun theShareCardNamesTheRecipientAndTheWords() {
        // The owner is confirming a specific message to a specific app; a card that said "share text" would be a yes
        // to something they never saw.
        val (what, detail) = dev.pocketagent.sysintent.SystemIntents.cardFacts(
            SystemIntent.ShareText("com.tencent.mm", "晚上好"),
        )!!

        assertTrue(what.contains("com.tencent.mm"), "recipient: $what")
        assertTrue(detail.contains("晚上好"), "text: $detail")
    }
}
