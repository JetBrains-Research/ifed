import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.AggregateEngineContext
import org.jetbrains.ifed.engine.tff.server.TffServerEngine
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readBytes

class TffExecutionEngineTest {
  fun resource(path: String) = ByteString(
    Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
      "Resource not found: $path"
    }.toURI()).toFile().readBytes()
  )

  fun resourcePath(path: String): Path =
    Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
      "Resource not found: $path"
    }.toURI())

  @Test
  fun testBatch1(@TempDir tempDir: Path) = runTest {
    val engine = TffServerEngine(1)
    val plan = resource("input/plan.bin")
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
    val expected = resource("expected/aggregated.bin").toByteArray()
    assert(actual.contentEquals(expected))
  }

  @Test
  fun testBatch2(@TempDir tempDir: Path) = runTest {
    val engine = TffServerEngine(2)
    val plan = resource("input/plan.bin")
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
    val expected = resource("expected/aggregated.bin").toByteArray()
    assert(actual.contentEquals(expected))
  }

  @Test
  fun testClientPhase() = runTest {
    val engine = TffServerEngine(1)
    val plan = resource("input/plan.bin")
    val actual = engine.createAgentPlan(plan, 4)
    val expected = resource("expected/clientPhase.bin")
    assert(actual.toByteArray().contentEquals(expected.toByteArray()))
  }
}
