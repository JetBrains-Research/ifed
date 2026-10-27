package org.jetbrains.ifed.agent.hive

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.agent.api.AgentApi
import org.jetbrains.ifed.agent.api.AgentStatus
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class StartReadinessTest {
  @TempDir
  lateinit var directory: Path

  @Test
  @OptIn(ExperimentalCoroutinesApi::class)
  fun `readiness follows a recovered dependency bootstrap`() = runTest {
    val marker = directory.resolve("ready")
    var engines = setOf(ExecutionEngineType.KOTLIN)
    val agent = mockk<AgentApi>()
    every { agent.status() } answers { AgentStatus(engines) }

    val monitor = launch { Start().awaitReadiness(listOf(agent), marker, pollMillis = 100) }
    runCurrent()
    assertFalse(Files.exists(marker))

    engines = setOf(ExecutionEngineType.KOTLIN, ExecutionEngineType.PYTORCH)
    advanceTimeBy(100)
    runCurrent()

    assertTrue(Files.exists(marker))
    monitor.join()
  }
}
