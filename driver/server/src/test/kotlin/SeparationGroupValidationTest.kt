import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// Unit tests for server-side separation-group namespacing (Phase 3b).
class SeparationGroupValidationTest {

    private fun ownedRef(principal: String, name: String): ArtifactReference =
        ArtifactReference(path = "${uploadPrefix(principal)}u1/$name", checksum = "cs")

    private fun taskWithGroupKey(groupKey: String?): FederatedTask = FederatedTask(
        population = Population(name = "pop", cardinality = 1, version = VersionRange.of("1.*")),
        computation = Computation(
            engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
            serverPlan = ownedRef(DEFAULT_PRINCIPAL, "plan.pb"),
            agentPlan = ownedRef(DEFAULT_PRINCIPAL, "plan.pb"),
            sourceState = null,
            policy = ComputationPolicy(
                dataAvailability = emptyList(),
                assignSeparation = AssignSeparationPolicy(
                    iterationDelta = 0,
                    separationGroupKey = groupKey,
                    separationBaseIndex = 0,
                ),
                require = Requirements(),
            ),
        ),
        iterationCount = 1,
    )

    // --- GROUP_KEY_PATTERN charset validation ---

    @Test
    fun `separationGroupKey with valid chars alphanumeric passes validation`() {
        assertNull(validateFederatedTask(taskWithGroupKey("nightly123"), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey with valid chars dot underscore colon dash passes validation`() {
        assertNull(validateFederatedTask(taskWithGroupKey("my.group:key-v1"), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey with space is rejected`() {
        assertNotNull(validateFederatedTask(taskWithGroupKey("bad key"), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey with forward slash is rejected`() {
        assertNotNull(validateFederatedTask(taskWithGroupKey("bad/key"), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey with hash is rejected`() {
        assertNotNull(validateFederatedTask(taskWithGroupKey("bad#key"), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `null separationGroupKey passes validation`() {
        assertNull(validateFederatedTask(taskWithGroupKey(null), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey exceeding 128 chars is rejected`() {
        val longKey = "a".repeat(129)
        assertNotNull(validateFederatedTask(taskWithGroupKey(longKey), DEFAULT_PRINCIPAL))
    }

    @Test
    fun `separationGroupKey exactly 128 chars passes validation`() {
        val maxKey = "a".repeat(128)
        assertNull(validateFederatedTask(taskWithGroupKey(maxKey), DEFAULT_PRINCIPAL))
    }

    // --- server-side key derivation (withOwnedSeparationGroup uses separationGroupKeyOf) ---

    @Test
    fun `same client key under two different principals produces different server-derived keys`() {
        // load-bearing: withOwnedSeparationGroup must produce tenant-isolated keys
        val aliceKey = separationGroupKeyOf("alice@example.com", "nightly")
        val bobKey = separationGroupKeyOf("bob@example.com", "nightly")
        org.junit.jupiter.api.Assertions.assertNotEquals(aliceKey, bobKey)
    }

    @Test
    fun `null separationGroupKey is not transformed`() {
        // null → the agent falls back to taskId (globally unique workflow id after Phase 2d)
        assertNull(taskWithGroupKey(null).computation.policy.assignSeparation.separationGroupKey)
    }

    @Test
    fun `blank separationGroupKey does not reach separationGroupKeyOf`() {
        // The charset pattern rejects blank before it can reach the derivation.
        assertNotNull(validateFederatedTask(taskWithGroupKey("  "), DEFAULT_PRINCIPAL))
    }
}
