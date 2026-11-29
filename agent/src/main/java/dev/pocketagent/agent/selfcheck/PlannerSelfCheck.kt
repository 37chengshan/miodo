/*
 * SC: the planner half of the device self-check.
 *
 * The device module cannot see the model stores (the dependency runs agent -> m0c-lib), so the model check is a
 * seam: [PlannerProbe] is declared where the session lives, and this file implements it with the one snapshot a run
 * actually uses. That matters — a check reading a different model than the task loop would be a report about a
 * configuration nobody runs.
 *
 * Rules kept here:
 *  - the report carries the provider, the model id and the endpoint **host**; never a URL with a query, never a key;
 *  - the reachability call is one minimal chat through the same [ModelProbe] the settings page uses;
 *  - a model that is not the build's eco model is a partial, named, not hidden.
 */
package dev.pocketagent.agent.selfcheck

import android.content.Context
import android.os.SystemClock
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.TestResult
import dev.pocketagent.m0c.selfcheck.PlannerProbe
import dev.pocketagent.m0c.selfcheck.SelfCheckSession
import dev.pocketagent.model.ModelRunSnapshot
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.selfcheck.ModelFacts
import dev.pocketagent.selfcheck.PlannerReachability
import dev.pocketagent.selfcheck.SelfCheckRunner
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.net.URI
import java.util.concurrent.TimeUnit

/** The planner a task started now would use, and whether one tiny call can reach it. */
class PlannerSnapshotProbe(
    context: Context,
    private val expectedEcoModel: String = SelfCheckRunner.EXPECTED_ECO_MODEL,
    private val snapshots: ModelSnapshots = ModelSnapshots.forApp(context.applicationContext),
    /** A short-budget probe; the MODEL item itself is bounded, and a hung socket must not consume its whole slot. */
    private val http: () -> ModelProbe = { ModelProbe(SHORT_PROBE_CLIENT) },
) : PlannerProbe {

    override fun facts(): ModelFacts {
        val snapshot = runCatching { snapshots.snapshot() }.getOrElse { error ->
            return ModelFacts(
                configured = false,
                expectedModel = expectedEcoModel,
                problem = "the planner configuration could not be read: ${error.javaClass.simpleName}",
            )
        }
        return factsOf(snapshot, { binding -> snapshots.credentialOf(binding) }, expectedEcoModel, http)
    }
}

/**
 * The pure part of the probe: a snapshot and a credential lookup in, facts out.
 *
 * Exposed so an agent JVM test can drive every branch with a fake snapshot and a fake probe; the Android object above
 * only supplies the app's stores and the short OkHttp client.
 */
internal fun factsOf(
    snapshot: ModelRunSnapshot,
    credentials: (RoleBinding.Ready) -> dev.pocketagent.secrets.PlannerCredential?,
    expectedEcoModel: String,
    probe: () -> ModelProbe,
): ModelFacts {
    val binding = snapshot.main as? RoleBinding.Ready
    if (binding == null) {
        val reason = (snapshot.main as? RoleBinding.Unavailable)?.reason?.name?.lowercase() ?: "not chosen"
        return ModelFacts(
            configured = false,
            expectedModel = expectedEcoModel,
            problem = "no planner model is configured ($reason)",
        )
    }
    val credential = runCatching { credentials(binding) }.getOrNull()
    if (credential == null) {
        return ModelFacts(
            configured = false,
            provider = binding.providerId,
            model = binding.modelId,
            baseHost = hostOf(binding.baseUrl),
            expectedModel = expectedEcoModel,
            problem = "the planner model's key is missing or unreadable",
        )
    }
    val t0 = SystemClock.elapsedRealtime()
    val result = runCatching {
        runBlocking {
            probe().testConnection(binding.providerId, binding.baseUrl, binding.modelId, credential.value)
        }
    }.getOrElse { error ->
        val latency = SystemClock.elapsedRealtime() - t0
        return ModelFacts(
            configured = true,
            provider = binding.providerId,
            model = binding.modelId,
            baseHost = hostOf(binding.baseUrl),
            expectedModel = expectedEcoModel,
            reachability = PlannerReachability(
                ok = false,
                latencyMs = latency,
                failure = error.javaClass.simpleName,
            ),
        )
    }
    val latency = SystemClock.elapsedRealtime() - t0
    return ModelFacts(
        configured = true,
        provider = binding.providerId,
        model = binding.modelId,
        baseHost = hostOf(binding.baseUrl),
        expectedModel = expectedEcoModel,
        reachability = reachabilityOf(result, latency),
    )
}

/** One reachability call, classified without the provider's body or the key. */
internal fun reachabilityOf(result: TestResult, latencyMs: Long): PlannerReachability = when (result) {
    is TestResult.Ok -> PlannerReachability(ok = true, httpStatus = 200, latencyMs = latencyMs)
    TestResult.BadKey -> PlannerReachability(ok = false, httpStatus = 401, latencyMs = latencyMs, failure = "bad key or forbidden")
    TestResult.NotFound -> PlannerReachability(ok = false, httpStatus = 404, latencyMs = latencyMs, failure = "address or model not found")
    TestResult.RateLimited -> PlannerReachability(ok = false, httpStatus = 429, latencyMs = latencyMs, failure = "rate limited")
    TestResult.NoCredit -> PlannerReachability(ok = false, httpStatus = 402, latencyMs = latencyMs, failure = "no credit")
    is TestResult.Unexpected -> PlannerReachability(
        ok = false,
        httpStatus = result.code.takeIf { it > 0 },
        latencyMs = latencyMs,
        failure = "unexpected reply",
    )
    TestResult.Timeout -> PlannerReachability(ok = false, latencyMs = latencyMs, failure = "timeout")
    TestResult.Network -> PlannerReachability(ok = false, latencyMs = latencyMs, failure = "network")
    TestResult.Tls -> PlannerReachability(ok = false, latencyMs = latencyMs, failure = "TLS")
}

/** Host only: a report never needs the path, and it must never contain a query that could carry a credential. */
private fun hostOf(baseUrl: String): String? = runCatching { URI(baseUrl).host }.getOrNull()

private val SHORT_PROBE_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(6, TimeUnit.SECONDS)
    .writeTimeout(6, TimeUnit.SECONDS)
    .callTimeout(8, TimeUnit.SECONDS)
    .build()

/**
 * What the Setup page constructs: the session over the real device port and this planner probe.
 *
 * Call sites do not need to know about [PlannerSnapshotProbe]; one function means a future screen cannot accidentally
 * omit the planner and turn MODEL into a permanent skip.
 */
object SelfCheckWiring {
    fun session(
        context: Context,
        expectedEcoModel: String = SelfCheckRunner.EXPECTED_ECO_MODEL,
        language: () -> String = { "zh" },
    ): SelfCheckSession = SelfCheckSession(
        context,
        planner = PlannerSnapshotProbe(context, expectedEcoModel),
        language = language,
    )
}
