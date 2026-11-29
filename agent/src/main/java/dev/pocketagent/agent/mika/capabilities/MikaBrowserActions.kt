package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot

/**
 * Lane C3: the browser App route through the host's one system-intent gate.
 *
 * `phone_open_link` calls [ScreenPort.openLink]; the product port only has the default `unsupported`. This adapter
 * takes a host callback that opens the URL in the named package **on the task's display**; the callback is the
 * approval/commit point, so this layer never sends anything itself. It then checks that the named browser is
 * actually in front before claiming the link opened. The opened page's source is recorded only on that verified
 * result, so a multi-page answer can cite the pages that really opened rather than the URLs the model said.
 *
 * **Do not wire this to `SystemIntent.OpenLink` or `SystemIntent.ShareText`:** those two are routed by
 * `SystemIntents.targetDisplay` to the owner's main display on purpose, and `IntentCommand.forDisplay` has no
 * shell form for them. On a virtual-display task they would either put the page in front of the owner or return
 * `not_supported`; this adapter refuses `opened_elsewhere` instead of silently following that route. The host's
 * task-display launcher (or the browser App's own UI route) must be the callback.
 *
 * The settings-page branch stays with the system-action path (C1): a settings action that reaches this browser
 * adapter is refused by name instead of pretending to be a web page.
 *
 * Text sharing has the same shape, with a callback supplied only when Lane B's approved task-display share/commit
 * contract lands; while it is absent [BrowserScreenPort.supportsShareText] is false, so `phone_share_text` is not
 * advertised. It never sends anything by itself; it opens the target's share sheet after the host gate.
 *
 * This adapter does not download and does not enumerate downloads: Chrome-style downloads land where the browser
 * puts them, and C2's granted-folder tools are the reader of that folder. There is no built-in [WebPort] in this
 * build, so there is no `web_downloads` to back.
 */
data class BrowserSource(val url: String, val packageName: String, val atMs: Long)

/**
 * The pages a browser App really showed, read from the browser's own URL bar in a task-display snapshot.
 *
 * This is the browser-App half of "multi-page sources": the model may navigate by taps, typing and back, but the
 * answer still has to cite the pages that were on screen. Only an `http(s)` address from the URL-bar control counts;
 * a placeholder ("Search or type URL") or a non-browser app does not. Consecutive repeats are collapsed, and the
 * list is bounded so one long session cannot grow without limit.
 *
 * Wiring: the coordinator calls [record] with each snapshot the run is about to give the model (after an observe or
 * an action). The returned page is the new source, or null when this look added nothing.
 */
class BrowserPageSources(
    private val maxPages: Int = 16,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val pages = mutableListOf<BrowserSource>()

    val sources: List<BrowserSource> get() = synchronized(pages) { pages.toList() }

    fun record(snapshot: com.wangzan101.mika.core.uistate.ScreenSnapshot): BrowserSource? {
        val pkg = snapshot.packageName ?: return null
        val url = snapshot.elements.firstNotNullOfOrNull { element ->
            val id = element.resourceId?.substringAfterLast('/')
            if (id !in URL_BAR_IDS) return@firstNotNullOfOrNull null
            element.name.trim().takeIf { candidate ->
                (candidate.startsWith("http://") || candidate.startsWith("https://")) &&
                    candidate.none(Char::isWhitespace)
            }
        } ?: return null
        synchronized(pages) {
            if (pages.lastOrNull()?.url == url) return null
            val page = BrowserSource(url, pkg, clock())
            pages += page
            while (pages.size > maxPages) pages.removeAt(0)
            return page
        }
    }

    private companion object {
        /** Chrome, Firefox and most in-app browsers use one of these controls for the page address. */
        val URL_BAR_IDS = setOf("url_bar", "omnibox", "search_box_text", "mozac_browser_toolbar_url_view")
    }
}


class MikaBrowserActions(
    /** The host's gated task-display open: Ok only after the browser really has the URL in front. */
    private val open: suspend (url: String, packageName: String) -> ActionResult,
    /** Null until Lane B's approved task-display share/commit path exists; the share tool is then not advertised. */
    private val share: (suspend (packageName: String, text: String) -> ActionResult)? = null,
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
        val result = open(url, pkg)
        if (result !is ActionResult.Ok) return result
        // The host opened the URL; the package the model named is proved here, after the fact, instead of being
        // assumed from the URL.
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
        val result = dispatch(packageName, text)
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
    private val pageSources: BrowserPageSources = BrowserPageSources(),
) : ScreenPort by delegate {

    /** Pages this run showed in the browser, read from the URL bar; the coordinator can put these on the card. */
    val sources: List<BrowserSource> get() = pageSources.sources

    override suspend fun snapshot(): ScreenSnapshot {
        val read = delegate.snapshot()
        pageSources.record(read)
        return read
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult =
        actions.openLink(action, uri, packageName) { snapshot().packageName }

    override suspend fun shareText(packageName: String, text: String): ActionResult =
        actions.shareText(packageName, text) { snapshot().packageName }

    override val supportsShareText: Boolean get() = actions.canShare
}
