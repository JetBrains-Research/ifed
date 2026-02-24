package org.jetbrains.ifed.engine.tff.server

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.CreateAgentPlanContext
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readBytes

class TffExecutionEngineTest {
  fun resourceBytes(path: String): ByteArray =
    Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
      "Resource not found: $path"
    }.toURI()).toFile().readBytes()

  fun resourcePath(path: String): Path =
    Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
      "Resource not found: $path"
    }.toURI())

  @Test
  fun testBatch1(@TempDir tempDir: Path) = runTest {
    val engine = TffServerEngine(1)
    val plan = resourcePath("input/plan.bin")
    val agentStatePaths = (1..3).map { i ->
      resourcePath("input/checkpoint$i.bin")
    }
    val aggrStatePath = tempDir.resolve("aggregated.bin")

    engine.aggregate(
      AggregateEngineContext(
        planPath = plan.toString(),
        agentStatePaths = agentStatePaths.map { it.toString() },
        aggrStatePath = aggrStatePath.toString()
      )
    )

    val actual = aggrStatePath.readBytes()
    val expected = resourceBytes("expected/aggregated.bin")
    assert(actual.contentEquals(expected))
  }

  @Test
  fun testBatch2(@TempDir tempDir: Path) = runTest {
    val engine = TffServerEngine(2)
    val plan = resourcePath("input/plan.bin")
    val agentStatePaths = (1..3).map { i ->
      resourcePath("input/checkpoint$i.bin")
    }
    val aggrStatePath = tempDir.resolve("aggregated.bin")

    engine.aggregate(
      AggregateEngineContext(
        planPath = plan.toString(),
        agentStatePaths = agentStatePaths.map { it.toString() },
        aggrStatePath = aggrStatePath.toString()
      )
    )

    val actual = aggrStatePath.readBytes()
    val expected = resourceBytes("expected/aggregated.bin")
    assert(actual.contentEquals(expected))
  }

  @Test
  fun testClientPhase(@TempDir tempDir: Path) = runTest {
    val engine = TffServerEngine(1)
    val plan = resourcePath("input/plan.bin")
    val agentPlanPath = tempDir.resolve("clientPhase.bin")
    val ctx = CreateAgentPlanContext(
      planPath = plan.toString(),
      iterationNumber = 4,
      agentPlanPath = agentPlanPath.toString()
    )

    engine.createAgentPlan(ctx)
    val expected = resourceBytes("expected/clientPhase.bin")
    assert(agentPlanPath.readBytes().contentEquals(expected))
  }
}
