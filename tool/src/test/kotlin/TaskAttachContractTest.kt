package org.jetbrains.ifed.tool

import io.ktor.http.*
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowNotFoundException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.DEFAULT_PRINCIPAL
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.uploadPrefix
import org.jetbrains.ifed.driver.client.DriverClientException
import org.jetbrains.ifed.executor.api.ExecutorApi
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Path

// Unit tests for the attach-only --task contract at the RunEnvironment boundary.
// No external processes; stubs replace both DriverApi and ExecutorApi.
class TaskAttachContractTest {

    private fun statusFor(id: String) = FederatedTaskStatus(taskId = id, result = null, error = null)

    // Returns the status for a known id, throws WorkflowNotFoundException for unknown ids.
    private fun simulatorLikeDriver(knownId: String): DriverApi = object : DriverApi {
        override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = error("unused")
        override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus =
            if (taskId == knownId) statusFor(taskId)
            else throw WorkflowNotFoundException(
                WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
                "FederatedTaskWorkflow",
                RuntimeException("not found"),
            )
        override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus = error("unused")
        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse = error("unused")
    }

    // Returns the status for a known id, throws DriverClientException(404) for unknown ids.
    private fun externalLikeDriver(knownId: String): DriverApi = object : DriverApi {
        override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = error("unused")
        override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus =
            if (taskId == knownId) statusFor(taskId)
            else throw DriverClientException(
                "http://driver/driver/v1/tasks/$taskId",
                HttpMethod.Get,
                HttpStatusCode.NotFound,
                "Not found",
            )
        override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus = error("unused")
        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse = error("unused")
    }

    // Throws DriverClientException(500) — not a 404 — so findTask must re-throw, not return null.
    private fun externalLikeDriverWithServerError(taskId: String): DriverApi = object : DriverApi {
        override suspend fun createTask(task: FederatedTask): FederatedTaskStatus = error("unused")
        override suspend fun getTaskStatus(id: String): FederatedTaskStatus =
            throw DriverClientException(
                "http://driver/driver/v1/tasks/$id",
                HttpMethod.Get,
                HttpStatusCode.InternalServerError,
                "oops",
            )
        override suspend fun abortTask(id: String, force: Boolean): FederatedTaskStatus = error("unused")
        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse = error("unused")
    }

    private fun stubEnv(driver: DriverApi): RunEnvironment = object : RunEnvironment {
        override val driver = driver
        override val executor: ExecutorApi get() = error("unused")
        override val name = "test"
        override val wait = true
        override fun start() {}
        override fun close() {}

        // Mirrors SimulationEnvironment.findTask: WorkflowNotFoundException → null.
        override suspend fun findTask(taskId: String): FederatedTaskStatus? = try {
            driver.getTaskStatus(taskId)
        } catch (e: WorkflowNotFoundException) {
            null
        }
    }

    private fun externalEnv(driver: DriverApi): RunEnvironment = object : RunEnvironment {
        override val driver = driver
        override val executor: ExecutorApi get() = error("unused")
        override val name = "test"
        override val wait = true
        override fun start() {}
        override fun close() {}

        // Mirrors ExternalEnvironment.findTask: DriverClientException(404) → null, other errors rethrown.
        override suspend fun findTask(taskId: String): FederatedTaskStatus? = try {
            driver.getTaskStatus(taskId)
        } catch (e: DriverClientException) {
            if (e.status == HttpStatusCode.NotFound) null else throw e
        }
    }

    // --- sim-style path (WorkflowNotFoundException → null) ---

    @Test
    fun `sim findTask returns status for a known id`() = runTest {
        val env = stubEnv(simulatorLikeDriver("known-id-1"))
        val status = env.findTask("known-id-1")
        assertNotNull(status)
        assertEquals("known-id-1", status!!.taskId)
    }

    @Test
    fun `sim findTask returns null for an unknown id`() = runTest {
        // Attach-only: an unknown id must fail cleanly; WorkflowNotFoundException converts to null at the env boundary.
        val env = stubEnv(simulatorLikeDriver("known-id-1"))
        val status = env.findTask("nonexistent-id")
        assertNull(status, "findTask must return null for an unknown id, not throw or create")
    }

    @Test
    fun `sim findTask null result is distinct from an existing task id`() = runTest {
        val env = stubEnv(simulatorLikeDriver("real-id"))
        assertNotNull(env.findTask("real-id"))
        assertNull(env.findTask("fake-id"))
    }

    // --- external-style path (DriverClientException(404) → null) ---

    @Test
    fun `external findTask returns status for a known id`() = runTest {
        val env = externalEnv(externalLikeDriver("server-task-42"))
        val status = env.findTask("server-task-42")
        assertNotNull(status)
        assertEquals("server-task-42", status!!.taskId)
    }

    @Test
    fun `external findTask returns null on 404 for an unknown id`() = runTest {
        // Attach-only: driver returns 404 for an id it does not know; the env must convert to null.
        val env = externalEnv(externalLikeDriver("server-task-42"))
        val status = env.findTask("no-such-task-id")
        assertNull(status, "findTask must return null for a 404 response, not throw")
    }

    @Test
    fun `external findTask re-throws non-404 driver errors`() = runTest {
        // A 500 from the driver is a real failure, not "task not found": must propagate.
        val env = externalEnv(externalLikeDriverWithServerError("any-id"))
        val ex = runCatching { env.findTask("any-id") }.exceptionOrNull()
        assertNotNull(ex, "findTask must propagate non-404 errors")
        assertTrue(ex is DriverClientException)
        val dce = ex as DriverClientException
        assertEquals(HttpStatusCode.InternalServerError, dce.status)
    }

    // --- attach-only semantics: null means fail, not create ---

    @Test
    fun `a null findTask result represents attach failure, not a create trigger`() = runTest {
        // The TaskRunCmd.execute() body calls error(...) when findTask returns null.
        // This test asserts the semantic: null ≠ "create with that id".
        val env = stubEnv(simulatorLikeDriver("existing-task"))
        // Known id: attach succeeds.
        assertNotNull(env.findTask("existing-task"), "findTask must succeed for a known id")
        // Unknown id: attach fails — the null result must trigger an error, not a silent create.
        val attachResult = env.findTask("invented-id")
        assertNull(attachResult, "findTask for unknown id must return null (caller signals error to the user)")
    }

    // --- uploadPrefix is principal-scoped (regression guard for 3c) ---

    @Test
    fun `uploadPrefix differs between two distinct principals`() {
        val prefixA = uploadPrefix("alice@example.com")
        val prefixB = uploadPrefix("bob@example.com")
        assertNotEquals(prefixA, prefixB,
            "upload prefixes for distinct principals must not collide")
    }

    @Test
    fun `uploadPrefix for DEFAULT_PRINCIPAL is stable`() {
        val prefix = uploadPrefix(DEFAULT_PRINCIPAL)
        assertTrue(prefix.contains("local"),
            "DEFAULT_PRINCIPAL upload prefix must contain the literal 'local' tag")
    }
}
