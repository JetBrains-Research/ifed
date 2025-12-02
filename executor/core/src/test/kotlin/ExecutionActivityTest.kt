import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.api.FinalizationArgs
import org.jetbrains.ifed.executor.api.PreparationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ExecutionActivityTest {
  @TempDir
  lateinit var tmpDir: Path

  fun context() = ServerEngineContext(tmpDir)

  @Test
  fun testAggregate() = runTest {
    val activity = ExecutionActivityImpl(context())
    val args = AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = ArtifactReference.inplaceText("""{"agg": "sum"}"""),
      sourceCheckpoints = ArtifactGroupReference(
        dir = "/sources",
        refs = listOf(
          ArtifactReference.inplaceText("1"),
          ArtifactReference.inplaceText("2"),
          ArtifactReference.inplaceText("3"),
        )
      ),
      targetCheckpoint = "/target",
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      storage = ArtifactStorageSpec.InPath
    )

    val result = activity.aggregate(args)
    assertEquals(result.checkpoint.path, "6")
  }

  @Test
  fun testPrepare() = runTest {
    val activity = ExecutionActivityImpl(context())
    val args = PreparationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.InPath,
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      plan = ArtifactReference.inplaceText("""{"prepare": "square"}"""),
      serverCheckpoint = ArtifactReference.inplaceText("3"),
      interCheckpoint = "",
      agentCheckpoint = "",
    )

    val result = activity.prepare(args)
    assertEquals(result.agentCheckpoint.path, "9")
    assertEquals(result.interCheckpoint.path, "9")
  }

  @Test
  fun testFinalize() = runTest {
    val activity = ExecutionActivityImpl(context())
    val args = FinalizationArgs(
      taskId = "1",
      storage = ArtifactStorageSpec.InPath,
      engine = ComputationEngine(type = ExecutionEngineType.JSON),
      plan = ArtifactReference.inplaceText("""{"finalize": "sum"}"""),
      interCheckpoint = ArtifactReference.inplaceText("9"),
      aggregatedCheckpoint = ArtifactReference.inplaceText("7"),
      serverCheckpoint = "",
    )

    val result = activity.finalize(args)
    assertEquals(result.checkpoint.path, "16")
  }
}
