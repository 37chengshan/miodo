package dev.pocketagent.m0c

import dev.pocketagent.contracts.json.stringOrNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * Mutation matrix from the oracle: with one switch on, every listed scenario must
 * fail its assertions. This proves the suite detects each disabled safety check
 * instead of passing tautologically.
 */
class MutationMatrixTest {
    @TestFactory
    fun matrix(): List<DynamicTest> {
        val tests = mutableListOf<DynamicTest>()
        for (mutation in OracleSpec.mutationNames()) {
            for (id in OracleSpec.mutationIds(mutation)) {
                tests += DynamicTest.dynamicTest("$mutation -> $id must fail") {
                    val spec = OracleSpec.scenario(id)
                    assertTrue(spec.stringOrNull("id") == id)
                    val mutations = OracleSpec.mutationsFor(mutation)
                    assertThrows(AssertionError::class.java) {
                        ScenarioAssertions.assertScenario(spec, ScenarioScripts.run(id, mutations))
                    }
                }
            }
        }
        return tests
    }
}
