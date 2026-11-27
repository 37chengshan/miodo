/*
 * F6b / ROUTE01: what a saved route asserts about the app it was recorded in, and what happens when the app disagrees.
 *
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/replay/{Route,Replayer}.kt — `Route.appVersions`,
 *             `RouteStep.before/after` anchors and the divergence branch of `Replayer.run`
 *   Licence: Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * ## What this adds to the replay this repository already had
 *
 * `RoutineReplay` (m0c-core) resolves a target against a live screen and verifies the step's `expect` texts. What it
 * could not know is *which build of the app* the route was recorded in: a button keeps its label across a redesign for
 * a while, so a route can run for a few steps on a page that no longer exists and only stop in the middle — usually
 * after a write. Mika records `appVersions` per package and checks the foreground package and "before" anchors before
 * every step, and stops on the first divergence; that is the rule this file restores.
 *
 * ## The three assertions, and why each is here
 *
 *  - **the app, and its version.** The route was recorded with `com.taobao.taobao 10.28.0` in front. A different app
 *    in front means the task is not the one the route belongs to; a different version means the page may have moved.
 *    The version is compared only when both sides have one — a phone that cannot read an app's version must not make
 *    every route unusable;
 *  - **the window.** The recorded window's package and activity, when the recording had them: a route for a *page*
 *    must not run on that app's home screen and hope the anchors save it;
 *  - **the anchors.** Up to three stable labels from the page the route starts on (Mika's `RouteAnchors.MAX`, with
 *    numbers and amounts excluded because they change every time). Two of three must be present, which is Mika's
 *    `minOf(2, size)` rule: one missing label is a page that was redesigned slightly, two is another page.
 *
 * ## What happens on a divergence
 *
 * Nothing is retried. The replay stops, the screen is re-read by the caller (it does not need a second observation from
 * here — the drift was seen in one), and the model takes over from the ordinary loop. [RouteRun.Drifted.uncertain] is
 * true when this run had already dispatched a write whose effect it could not confirm, and the only safe next step for
 * such a run is reconciliation, not a replay of the same step. That is the same rule `SAFE01` puts on the gate, applied
 * one layer up where the route knows what it was trying to do.
 */
package dev.pocketagent.agent.routines

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.routines.ReplayHost
import dev.pocketagent.routines.ReplayNode
import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineOutcome
import dev.pocketagent.routines.RoutineReplay
import dev.pocketagent.routines.RoutineStopReason
import dev.pocketagent.routines.Submitted
import java.io.File

/** What the phone says about the app and page in front, at the moment a route is about to run or just after a step. */
data class RouteLiveScreen(
    val appPackage: String,
    /** The app's `versionName`, or empty when it cannot be read. Compared only when both sides have one. */
    val appVersion: String = "",
    /** The activity's component name, or null when the backend cannot resolve it. */
    val activity: String? = null,
    /** Every label on the page now, trimmed. The anchors are matched against this set. */
    val labels: Set<String> = emptySet(),
)

/**
 * What a route asserts about where it was recorded.
 *
 * [anchors] are labels, not ids: an id survives a redesign and would then point at a different control, while a page's
 * words are what a person sees change. Mika's exclusion list is kept ([VOLATILE]): a price, a count or a clock reading
 * is never an anchor, because it differs on every visit.
 */
data class RouteGuard(
    val appPackage: String,
    val appVersion: String = "",
    val activity: String? = null,
    val anchors: List<String> = emptyList(),
    /** How many of [anchors] must be present. Mika's `minOf(2, size)`: one missing may be a redesign, two is a page. */
    val needed: Int = minOf(2, anchors.size),
) {
    /** Nothing was recorded about the page: only the package and the version can be asserted. */
    val pageKnown: Boolean get() = anchors.isNotEmpty() || activity != null

    companion object {
        /** What a recording keeps: up to three labels, each short and non-numeric. */
        const val MAX_ANCHORS = 3
        const val MAX_LABEL_LEN = 12

        /** Digits, currency marks and percents: the things that change between two visits to the same page. */
        val VOLATILE = Regex("[0-9０-９¥￥$€£%]")

        /**
         * The guard for a recording taken on [live].
         *
         * [labels] is filtered here rather than by the caller so every recorder excludes the same things; a label that
         * is blank, longer than [MAX_LABEL_LEN] (a whole paragraph) or contains a number is not an anchor.
         */
        fun record(live: RouteLiveScreen, labels: Iterable<String> = live.labels): RouteGuard {
            val anchors = labels.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.length <= MAX_LABEL_LEN && !VOLATILE.containsMatchIn(it) }
                .distinct()
                .take(MAX_ANCHORS)
                .toList()
            return RouteGuard(
                appPackage = live.appPackage,
                appVersion = live.appVersion,
                activity = live.activity,
                anchors = anchors,
                needed = minOf(2, anchors.size),
            )
        }
    }
}

/** Why a route no longer fits the app in front of it. */
sealed interface RouteDrift {
    /** The foreground app is not the one the route was recorded in. */
    data class WrongApp(val recorded: String, val now: String) : RouteDrift

    /** Same app, another version. [unknown] is true when one side could not be read (then this is never produced). */
    data class VersionChanged(val recorded: String, val now: String) : RouteDrift

    /** Same app and version, another page: the recorded activity is not the one in front. */
    data class WrongPage(val recorded: String, val now: String?) : RouteDrift

    /** The recorded page's words are not there any more — a redesign, a renamed control, a different tab. */
    data class AnchorsGone(val recorded: List<String>, val seen: Int, val needed: Int) : RouteDrift

    /** One line the owner (and a trace) can read. Never a stack, never a coordinate. */
    fun describe(): String = when (this) {
        is WrongApp -> "the app in front is $now, not $recorded"
        is VersionChanged -> "$recorded changed to $now"
        is WrongPage -> "the page is ${now ?: "unknown"}, not $recorded"
        is AnchorsGone -> "the page no longer shows ${recorded.joinToString(", ")} ($seen of $needed needed)"
    }
}

/**
 * The three assertions, as one function.
 *
 * Pure, and deliberately ordered: the app first (nothing else means anything in another app), then the version, then
 * the page. The first one that fails is the answer — reporting three would tell the owner to fix three things when the
 * one that matters is the app.
 */
object RouteDriftCheck {

    fun against(guard: RouteGuard, live: RouteLiveScreen): RouteDrift? {
        if (guard.appPackage.isNotBlank() && live.appPackage != guard.appPackage) {
            return RouteDrift.WrongApp(guard.appPackage, live.appPackage)
        }
        // Both sides must have a version: a phone that cannot read one would otherwise make every route unusable, and
        // "we do not know" is not "it changed".
        if (guard.appVersion.isNotBlank() && live.appVersion.isNotBlank() && guard.appVersion != live.appVersion) {
            return RouteDrift.VersionChanged(guard.appVersion, live.appVersion)
        }
        val recordedActivity = guard.activity?.takeIf { it.isNotBlank() }
        val nowActivity = live.activity?.takeIf { it.isNotBlank() }
        if (recordedActivity != null && nowActivity != null && recordedActivity != nowActivity) {
            return RouteDrift.WrongPage(recordedActivity, nowActivity)
        }
        if (guard.anchors.isNotEmpty()) {
            val seen = guard.anchors.count { it in live.labels }
            if (seen < guard.needed) return RouteDrift.AnchorsGone(guard.anchors, seen, guard.needed)
        }
        return null
    }
}

/**
 * How a guarded run ended.
 *
 * [Drifted.uncertain] is the one a caller must not retry: true means a step was dispatched and its own expectation was
 * never confirmed before the page turned out to be the wrong one, so the device may be halfway through something. That
 * goes to reconciliation (`NEEDS_RECONCILE`), never to a second attempt.
 */
sealed interface RouteRun {
    data class Completed(val steps: Int) : RouteRun

    data class Drifted(
        val atStep: Int,
        val drift: RouteDrift,
        val stepsDone: Int,
        val uncertain: Boolean = false,
    ) : RouteRun

    /** The route itself stopped (a target that is gone, a refused gate, a missing parameter). Never retried. */
    data class Stopped(val atStep: Int, val reason: RoutineStopReason, val detail: String?) : RouteRun
}

/**
 * [RoutineReplay] plus the assertions, as one run.
 *
 * The replay machine is untouched; this drives its turns and asks the guard between them. That split is why the drift
 * rule is a few lines here instead of a fourth branch inside the core state machine, and why the core's own tests keep
 * passing unchanged.
 *
 * [live] is called **once per turn**, and it must return the screen the replay is about to act on: a guard checked
 * against a screen from two turns ago would pass on a page that is no longer there.
 */
class GuardedRoute(
    private val routine: Routine,
    private val guard: RouteGuard,
    private val values: Map<String, String>,
    private val host: ReplayHost,
    private val live: () -> RouteLiveScreen,
    private val waitTurns: Int = 30,
) {
    private val replay = RoutineReplay(routine, values, host, waitTurns)

    /** Steps whose action was dispatched and whose expectation has not been confirmed. */
    private var unconfirmed = 0

    fun run(): RouteRun {
        // Before the first action: the app and the page the route was recorded on.
        RouteDriftCheck.against(guard, live())?.let { drift ->
            return RouteRun.Drifted(atStep = 0, drift = drift, stepsDone = 0, uncertain = false)
        }
        while (true) {
            val before = replay.currentStep
            val advanced = replay.turn()
            val outcome = replay.outcome
            if (outcome is RoutineOutcome.Completed) return RouteRun.Completed(outcome.steps)
            if (outcome is RoutineOutcome.Stopped) return RouteRun.Stopped(outcome.step, outcome.reason, outcome.detail)
            // A step that dispatched is unconfirmed until the next turn's verify; the replay's own phase says which.
            val step = routine.steps.getOrNull(replay.currentStep)
            unconfirmed = if (step?.expect.isNullOrEmpty() && replay.currentStep > before) 0 else 1
            if (!advanced) break
            // Between steps: the page may have moved to one the route does not describe, and that is checked before the
            // next action rather than after it.
            RouteDriftCheck.against(guard, live())?.let { drift ->
                return RouteRun.Drifted(
                    atStep = replay.currentStep,
                    drift = drift,
                    stepsDone = replay.currentStep,
                    // A dispatch that has not been confirmed is exactly the "result unknown" a retry must never touch.
                    uncertain = unconfirmed > 0,
                )
            }
        }
        // Only reachable if the replay stopped without an outcome, which its contract forbids; fail closed.
        return RouteRun.Stopped(replay.currentStep, RoutineStopReason.STALE, "the replay ended without an outcome")
    }
}

/**
 * Where a route's guard lives: one small file per route, next to the route itself.
 *
 * A side file rather than a field on `Routine`: that type is `m0c-core`'s and its on-disk format is versioned, so
 * adding a field there would move the format for every saved route including the ones already on a phone. This file
 * has its own version for the same reason, and a guard that does not parse is *absent* (the route still runs, with the
 * package check only) rather than making the route unreadable.
 */
class RouteGuardStore(private val root: File) {

    private fun fileFor(id: String): File = File(root, "$id.guard.json")

    fun save(id: String, guard: RouteGuard): Boolean {
        if (!root.isDirectory && !root.mkdirs()) return false
        return try {
            val file = fileFor(id)
            val tmp = File(root, "${id}.guard.tmp")
            tmp.writeText(encode(guard))
            tmp.renameTo(file) || runCatching { tmp.copyTo(file, overwrite = true); tmp.delete() }.isSuccess
        } catch (e: java.io.IOException) {
            false
        }
    }

    fun load(id: String): RouteGuard? {
        val file = fileFor(id)
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return decode(text)
    }

    fun delete(id: String): Boolean = fileFor(id).delete()

    private fun encode(guard: RouteGuard): String = Json.stringify(
        jsonObject(
            "version" to JsonValue.JsonNumber(VERSION.toDouble()),
            "app" to JsonValue.JsonString(guard.appPackage),
            "appVersion" to JsonValue.JsonString(guard.appVersion),
            "anchors" to jsonArray(guard.anchors.map { JsonValue.JsonString(it) }),
            "needed" to JsonValue.JsonNumber(guard.needed.toDouble()),
        ).let { base ->
            val activity = guard.activity?.takeIf { it.isNotBlank() }
            if (activity == null) base else JsonValue.JsonObject(base.fields + ("activity" to JsonValue.JsonString(activity)))
        },
    )

    private fun decode(text: String): RouteGuard? {
        val root = runCatching { Json.parse(text) }.getOrNull() as? JsonValue.JsonObject ?: return null
        val version = (root["version"] as? JsonValue.JsonNumber)?.value?.toInt() ?: return null
        if (version != VERSION) return null
        val app = root.stringOrNull("app") ?: return null
        val anchors = (root["anchors"] as? JsonValue.JsonArray)?.items
            ?.mapNotNull { (it as? JsonValue.JsonString)?.value }
            .orEmpty()
        return RouteGuard(
            appPackage = app,
            appVersion = root.stringOrNull("appVersion").orEmpty(),
            activity = root.stringOrNull("activity"),
            anchors = anchors,
            needed = (root["needed"] as? JsonValue.JsonNumber)?.value?.toInt() ?: minOf(2, anchors.size),
        )
    }

    private companion object {
        /** Its own version, independent of the route format: a guard this build cannot read is simply absent. */
        const val VERSION = 1
    }
}

/**
 * The nodes a [ReplayHost] reported, as the labels a guard asserts on.
 *
 * Free function rather than a method on the host: the host's job is to act, and every caller that has an observation
 * can produce the label set without depending on which host it is.
 */
fun RouteLiveScreen.withLabels(nodes: List<ReplayNode>?): RouteLiveScreen =
    if (nodes == null) this else copy(labels = nodes.mapNotNull { it.label?.trim()?.takeIf { l -> l.isNotEmpty() } }.toSet())

/** The activity of the application window [pkg] owns, when the observation carries one. */
fun activityFor(observation: dev.pocketagent.contracts.Observation, pkg: String): String? =
    observation.windows.firstOrNull { it.pkg == pkg && it.type == dev.pocketagent.contracts.WindowType.APPLICATION }?.activity
