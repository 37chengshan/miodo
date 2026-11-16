package dev.pocketagent.m0c

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Minimal single-thread "main looper" for the stop/observation schedules. */
class SingleThreadLooper {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "test-main-looper").apply { isDaemon = true }
    }

    fun call(timeoutMillis: Long = 2_000L, block: () -> dev.pocketagent.contracts.Observation): dev.pocketagent.contracts.Observation =
        executor.submit(block).get(timeoutMillis, TimeUnit.MILLISECONDS)

    fun post(block: () -> Unit) {
        executor.execute(block)
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
