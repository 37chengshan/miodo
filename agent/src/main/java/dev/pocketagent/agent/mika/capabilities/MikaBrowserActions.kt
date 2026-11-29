package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import dev.pocketagent.sysintent.SystemIntent

/**
 * Lane C3: the browser App route through the host's one system-intent gate.
 *
 * `phone_open_link` calls [ScreenPort.openLink]; the product port only has the default `unsupported`. This adapter
 * maps a web link to the host's [SystemIntent.OpenLink] — already owner-approved and started on the task display
 * by the same gate the old planner used — and then checks that the named browser is actually in front before
 * claiming the link opened. The opened page's source is recorded only on that verified result, so a multi-page
 * answer can cite the pages that really opened rather than the URLs the model said.
 *
 * The settings-page branch stays with the system-action path (C1): a settings action that reaches this browser
 * adapter is refused by name instead of pretending to be a web page.
 *
 * Text sharing is the same mapping ([SystemIntent.ShareText]), but the callback is optional: Lane B's approved
 * share/commit contract is not landed yet, and while it is absent [BrowserScreenPort.supportsShareText] is false,
 * so `phone_share_text` is not advertised. It never sends anything by itself; it opens the target's share sheet
 * after the host gate, exactly as the tool's contract says.
 *
 * This adapter does not download and does not enumerate downloads: Chrome-style downloads land where the browser
 * puts them, and C2's granted-folder tools are the reader of that folder. There is no built-in [WebPort] in this
 * build, so there is no `web_downloads` to back.
 */
data class BrowserSource(val url: String, val packageName: String, val atMs: Long)

class MikaBrowserActions(
    /** The host's gated submit for one link: Ok only after the system took it, with the owner card handled inside. */
    private val open: suspend (SystemIntent.OpenLink) -> ActionResult,
    /** Null until Lane B's approved share/commit path exists; the share tool is then not advertised. */
    private val share: (suspend (SystemIntent.ShareText) -> ActionResult)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val opened = mutableListOf<BrowserSource>()

    /** Pages this run really opened, in order; a failed or elsewhere result adds nothing. */
    val sources: List<BrowserSource> get() = synchronized(opened) { opened.toList() }

    val canShare: Boolean get() = share != null

    suspend fun openLink(
        action: String?,
        uri: String?,
        packageName: String?,
        /** The package actually in front after the host's submit; production must wait for it, not guess. */
        foreground: suspend () -> String?,
    ): ActionResult {
        if (action != null) {
            return ActionResult.Failed(
                "settings_link_not_backed",
                "Settings pages go through the system-action adapter, not the browser route.",
            )
        }
        val url = uri?.trim().orEmpty()
        val pkg = packageName?.trim().orEmpty()
        if (url.isEmpty() || pkg.isEmpty()) {
            return ActionResult.Failed("invalid_link", "A web link needs both uri and package.")
        }
        val result = open(SystemIntent.OpenLink(url))
        if (result !is ActionResult.Ok) return result
        // The intent names no package (the system picks the browser), so the package the model named is proved
        // here, after the fact, instead of being assumed from the URL.
        if (foreground() != pkg) {
            return ActionResult.Failed(
                "opened_elsewhere",
                "$pkg was asked to open the link but is not in front; observe the screen before using it.",
            )
        }
        synchronized(opened) { opened += BrowserSource(url, pkg, clock()) }
        return result
    }

    suspend fun shareText(
        packageName: String,
        text: String,
        foreground: suspend () -> String?,
    ): ActionResult {
        val dispatch = share
            ?: return ActionResult.Failed("share_not_backed", "Text sharing has no approved host path yet.")
        val result = dispatch(SystemIntent.ShareText(packageName, text))
        if (result is ActionResult.Ok && foreground() != packageName) {
            return ActionResult.Failed(
                "opened_elsewhere",
                "$packageName is not in front after the share hand-off; observe the screen before using it.",
            )
        }
        return result
    }
}

/**
 * The decorator the Mika dispatcher sees: every other [ScreenPort] method is the product port's, and the two
 * browser hand-offs are now backed. `supportsShareText` is true only when [MikaBrowserActions] has a share callback.
 */
class BrowserScreenPort(
    private val delegate: ScreenPort,
    private val actions: MikaBrowserActions,
) : ScreenPort by delegate {

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult =
        actions.openLink(action, uri, packageName) { delegate.snapshot().packageName }

    override suspend fun shareText(packageName: String, text: String): ActionResult =
        actions.shareText(packageName, text) { delegate.snapshot().packageName }

    override val supportsShareText: Boolean get() = actions.canShare
}
