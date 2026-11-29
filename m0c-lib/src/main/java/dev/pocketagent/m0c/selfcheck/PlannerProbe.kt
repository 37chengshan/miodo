/*
 * The one thing the device layer cannot answer by itself: the planner the task loop will actually use.
 *
 * The agent module implements this (it owns the model stores and the probe), and the UI passes it into
 * [SelfCheckSession]. Keeping the interface here rather than importing the agent from the device module keeps the
 * dependency direction unchanged (agent -> m0c-lib), and lets a JVM test supply a fake.
 */
package dev.pocketagent.m0c.selfcheck

import dev.pocketagent.selfcheck.ModelFacts

fun interface PlannerProbe {
    /** Blocking; the runner calls it on its item thread. Never throws for an ordinary network failure. */
    fun facts(): ModelFacts
}
