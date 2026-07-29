package org.jetbrains.ifed.driver.core

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.IterationCursor
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.api.temporal.WorkflowComputation
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration

// Uses ObjectMapper without KotlinModule to prove @NoArg generates the needed no-arg constructor.
class ClientDrivenSerializationTest {

    // durationModule registered to match Temporal's ISO-string Duration format; KotlinModule intentionally absent.
    private val mapper = ObjectMapper()
        .registerModule(durationModule)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun roundtrip(value: Any): String = mapper.writeValueAsString(value)
    private inline fun <reified T> deserialize(json: String): T = mapper.readValue(json, T::class.java)

    // --- FederatedIterationSpec round-trip ---

    @Test
    fun `FederatedIterationSpec round-trips through a no-Kotlin-module ObjectMapper`() {
        val spec = FederatedIterationSpec(
            afterIteration = 3L,
            sourceState = ArtifactReference("state/result.pb", "abc123"),
            cardinality = 5,
        )
        val json = roundtrip(spec)
        val restored = deserialize<FederatedIterationSpec>(json)
        assertEquals(spec.afterIteration, restored.afterIteration)
        assertEquals(spec.sourceState.path, restored.sourceState.path)
        assertEquals(spec.cardinality, restored.cardinality)
    }

    @Test
    fun `FederatedIterationSpec JSON missing cardinality deserializes to null`() {
        val json = """{"afterIteration":0,"sourceState":{"path":"s.pb","checksum":"chk"}}"""
        val spec = deserialize<FederatedIterationSpec>(json)
        assertNull(spec.cardinality) { "cardinality must be null when absent" }
    }

    @Test
    fun `FederatedIterationSpec JSON with unknown extra field still deserializes`() {
        // Wire-compat: a newer sender may add fields the current deserializer does not know about.
        val json = """{"afterIteration":2,"sourceState":{"path":"s.pb","checksum":"chk"},"unknownFutureField":"x","anotherUnknown":42}"""
        val spec = deserialize<FederatedIterationSpec>(json)
        assertEquals(2L, spec.afterIteration)
        assertEquals("s.pb", spec.sourceState.path)
    }

    // --- FederatedIterationStatus round-trip ---

    @Test
    fun `FederatedIterationStatus round-trips through a no-Kotlin-module ObjectMapper`() {
        val status = FederatedIterationStatus(
            iterationNumber = 1L,
            iterationId = "wf-abc-123",
            storage = ArtifactStorageSpec.Fs(rootDir = Path.of("/tmp")),
            sourceChecksum = "src-csum",
            targetState = ArtifactReference("iterations/1/result.state", "csum"),
            error = null,
        )
        val json = roundtrip(status)
        val restored = deserialize<FederatedIterationStatus>(json)
        assertEquals(status.iterationNumber, restored.iterationNumber)
        assertEquals(status.iterationId, restored.iterationId)
        assertEquals(status.sourceChecksum, restored.sourceChecksum)
        assertEquals(status.targetState?.path, restored.targetState?.path)
        assertNull(restored.error)
    }

    // --- IterationCursor round-trip ---

    @Test
    fun `IterationCursor round-trips through a no-Kotlin-module ObjectMapper`() {
        val cursor = IterationCursor(
            requestedIteration = 2L,
            completedIteration = 1L,
            latest = FederatedIterationStatus(
                iterationNumber = 1L,
                iterationId = "wf-iter-1",
                storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
                sourceChecksum = "src-csum",
            ),
        )
        val json = roundtrip(cursor)
        val restored = deserialize<IterationCursor>(json)
        assertEquals(cursor.requestedIteration, restored.requestedIteration)
        assertEquals(cursor.completedIteration, restored.completedIteration)
        assertEquals(1L, restored.latest?.iterationNumber)
    }

    @Test
    fun `IterationCursor with null latest round-trips correctly`() {
        val cursor = IterationCursor(requestedIteration = 0L, completedIteration = 0L, latest = null)
        val json = roundtrip(cursor)
        val restored = deserialize<IterationCursor>(json)
        assertNull(restored.latest)
    }

    // --- WorkflowIteration round-trip ---

    @Test
    fun `WorkflowIteration round-trips through a no-Kotlin-module ObjectMapper`() {
        val iteration = WorkflowIteration(
            taskId = "task-1",
            iterationNumber = 2L,
            population = Population(name = "pop", cardinality = 3, version = VersionRange.of("1.0.0")),
            computation = WorkflowComputation(
                engine = ComputationEngine(),
                workDir = "work",
                serverPlan = ArtifactReference("plan.pb", ""),
                agentPlan = ArtifactReference("agent.pb", "chk"),
                sourceState = ArtifactReference("state.pb", "s-chk"),
                policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
            ),
            storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
            targetState = "target/result.state",
            accessTtl = Duration.ofMinutes(15),
            metrics = null,
        )
        val json = roundtrip(iteration)
        val restored = deserialize<WorkflowIteration>(json)
        assertEquals(iteration.taskId, restored.taskId)
        assertEquals(iteration.iterationNumber, restored.iterationNumber)
        assertEquals(iteration.targetState, restored.targetState)
    }

    // --- replay-compat: WorkflowIteration JSON with an unknown extra field still deserializes ---

    @Test
    fun `WorkflowIteration JSON with unknown field still deserializes (wire-compat)`() {
        // Simulates a payload from a newer driver that added a field this version does not know.
        val baseIteration = WorkflowIteration(
            taskId = "task-old",
            iterationNumber = 1L,
            population = Population(name = "pop", cardinality = 1, version = VersionRange.of("0.0.0")),
            computation = WorkflowComputation(
                engine = ComputationEngine(),
                workDir = "work",
                serverPlan = ArtifactReference("", ""),
                agentPlan = ArtifactReference("", ""),
                sourceState = ArtifactReference("", ""),
                policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
            ),
            storage = ArtifactStorageSpec.Fs(rootDir = Path.of("")),
            targetState = "",
            accessTtl = Duration.ofMinutes(15),
            metrics = null,
        )
        val tree = mapper.valueToTree<ObjectNode>(baseIteration)
        tree.put("unknownFutureField", "some-value")
        val json = mapper.writeValueAsString(tree)

        val restored = deserialize<WorkflowIteration>(json)
        assertEquals("task-old", restored.taskId)
    }
}
