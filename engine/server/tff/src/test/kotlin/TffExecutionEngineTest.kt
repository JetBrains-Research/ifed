import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.engine.server.api.AggregateEngineContext
import org.jetbrains.ifed.engine.server.api.CreateAgentPlanContext
import org.jetbrains.ifed.engine.server.tff.TffServerEngine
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
        plan = plan,
        agentStatePaths = agentStatePaths,
        aggrStatePath = aggrStatePath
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
        plan = plan,
        agentStatePaths = agentStatePaths,
        aggrStatePath = aggrStatePath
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
    val ctx = CreateAgentPlanContext(
      plan = plan,
      iterationNumber = 4,
      agentPlan = tempDir.resolve("clientPhase.bin")
    )

    engine.createAgentPlan(ctx)
    val expected = resourceBytes("expected/clientPhase.bin")
    assert(ctx.agentPlan.readBytes().contentEquals(expected))
  }
}
