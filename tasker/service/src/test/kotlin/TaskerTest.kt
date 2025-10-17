package org.jetbrains.ifed.tasker.service

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.workflow.temporal.server.WorkflowServer
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path


@Testcontainers
class TaskerTest {
    companion object {
        val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
    }

    @Container
    val workflowServer = WorkflowServer(rootDir)

    @Test
    fun testWorks() = runTest {
        println("Workflow server endpoint: ${workflowServer.endpoint}")
        assert(true)
    }
}