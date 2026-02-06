package org.jetbrains.ifed.agent.factory

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentFactoryTest {
  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `test agent factory creates runtime with config`() = runBlocking {
    val config = agentConfig {
      serverEndpoint("http://localhost:50004")
      population("/test")
      cacheDir(tempDir)
      dataset("test-dataset", listOf(
        mapOf("x" to 1.0, "y" to 2.0),
        mapOf("x" to 3.0, "y" to 4.0)
      ))
    }

    val agent = AgentFactory.create(config)
    val initialStatus = agent.status()
    assertTrue(initialStatus.alive)
    agent.close()
  }

  @Test
  fun `test agent factory config builder requires fields`() {
    val builder = AgentFactoryConfigBuilder()

    var thrown = false
    try {
      builder.build()
    } catch (e: IllegalStateException) {
      thrown = true
    }

    assertTrue(thrown, "Should throw when required fields are missing")
  }

  @Test
  fun `test agent lifecycle`() = runBlocking {
    val config = AgentFactoryConfig(
      serverEndpoint = "http://localhost:50004",
      population = "/test",
      version = "1.0.0",
      cacheDir = tempDir
    )

    AgentFactory.create(config).use { agent ->
      agent.start()

      val status = agent.status()
      assertTrue(status.alive)

      delay(100)
      val stopStatus = agent.stop()
      assertFalse(stopStatus.alive)
    }
  }
}
