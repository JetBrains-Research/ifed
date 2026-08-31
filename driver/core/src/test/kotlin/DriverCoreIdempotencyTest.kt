package org.jetbrains.ifed.driver.core

import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path

class DriverCoreIdempotencyTest {

    @RegisterExtension
    val testWorkflowExtension: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .registerWorkflowImplementationTypes(FederatedTaskWorkflowImpl::class.java)
        .setDoNotStart(true)
        .build()

    private fun makeCore(testEnv: TestWorkflowEnvironment): DriverCore =
        DriverCore(
            testEnv.workflowClient,
            ArtifactStorageSpec.Fs(rootDir = Path.of("/tmp")),
            temporalUiUrl = "http://ui",
        )

    private fun makeTask() = FederatedTask(
        population = Population(name = "test/pop", cardinality = 1, version = VersionRange.of("1.*")),
        computation = Computation(
            engine = ComputationEngine(),
            workDir = "work",
            serverPlan = ArtifactReference("plan.pb", ""),
            agentPlan = ArtifactReference("agent_plan.pb", ""),
            sourceState = null,
            policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), Requirements()),
        ),
        iterationCount = 1,
    )

    // The task url is the only place the create response carries a run id.
    private fun runIdOf(taskUrl: String): String = taskUrl.substringAfterLast('/')

    @Test
    fun `the same idempotency key twice returns the same task`(testEnv: TestWorkflowEnvironment) = runTest {
        val core = makeCore(testEnv)
        val first = core.createTask(makeTask(), "key-1")
        val second = core.createTask(makeTask(), "key-1")
        assertEquals(first.taskId, second.taskId, "a retried create must land on the task the first attempt made")
        assertEquals(DriverCore.taskIdForKey("key-1"), first.taskId, "the key must decide the task id")
        assertEquals(first.taskUrl, second.taskUrl, "the retry must answer with the run the first attempt started")
        assertTrue(runIdOf(second.taskUrl!!).isNotEmpty(), "the retry must name the running run, got ${second.taskUrl}")
        core.close()
    }

    @Test
    fun `different idempotency keys create different tasks`(testEnv: TestWorkflowEnvironment) = runTest {
        val core = makeCore(testEnv)
        val first = core.createTask(makeTask(), "key-1")
        val second = core.createTask(makeTask(), "key-2")
        assertNotEquals(first.taskId, second.taskId, "two logical creates must be two tasks")
        core.close()
    }

    @Test
    fun `without a key every create is a new task`(testEnv: TestWorkflowEnvironment) = runTest {
        val core = makeCore(testEnv)
        val first = core.createTask(makeTask(), null)
        val second = core.createTask(makeTask(), null)
        assertNotEquals(first.taskId, second.taskId, "without a key the driver cannot tell a retry from a new task")
        core.close()
    }

    @Test
    fun `a task id derived from a key hides the key and looks like any other task id`() {
        val id = DriverCore.taskIdForKey("key-1")
        assertEquals(id, DriverCore.taskIdForKey("key-1"), "the same key must derive the same id")
        assertNotEquals(id, DriverCore.taskIdForKey("key-2"), "different keys must derive different ids")
        assertTrue(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")), "got $id")
        assertFalse(id.contains("key-1"), "the id must not carry the caller's key")
    }
}
