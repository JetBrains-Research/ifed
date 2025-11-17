package org.jetbrains.ifed.aggregator.engine.tff

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.contentEquals
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class TffExecutionEngineTest {
  fun resource(path: String) = ByteString(
    Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
      "Resource not found: $path"
    }.toURI()).toFile().readBytes()
  )

  @Test
  fun testBatch1() = runTest {
    val engine = TffExecutionEngine(1)
    val plan = resource("input/plan.bin")
    val checkpoints = Channel<ByteString>(3)
    for (i in 1..3) {
      val checkpoint = resource("input/checkpoint$i.bin")
      checkpoints.send(checkpoint)
    }

    checkpoints.close()
    val actual = engine.aggregate(plan, checkpoints)
    val expected = resource("expected/aggregated.bin")
    assert(actual.contentEquals(expected.toByteArray()))
  }

  @Test
  fun testBatch2() = runTest {
    val engine = TffExecutionEngine(2)
    val plan = resource("input/plan.bin")
    val checkpoints = Channel<ByteString>(3)
    for (i in 1..3) {
      val checkpoint = resource("input/checkpoint$i.bin")
      checkpoints.send(checkpoint)
    }

    checkpoints.close()
    val actual = engine.aggregate(plan, checkpoints)
    val expected = resource("expected/aggregated.bin")
    assert(actual.contentEquals(expected.toByteArray()))
  }

  @Test
  fun testClientPhase() = runTest {
    val engine = TffExecutionEngine(1)
    val plan = resource("input/plan.bin")
    val actual = engine.createClientPlan(plan, 4)
    val expected = resource("expected/clientPhase.bin")
    assert(actual.contentEquals(expected.toByteArray()))
  }
}
