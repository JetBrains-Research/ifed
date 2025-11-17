import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.aggregator.api.AggregationArgs
import org.jetbrains.ifed.aggregator.core.ExecutionActivityImpl
import org.jetbrains.ifed.aggregator.core.ExecutionEngineContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AggregationActivityTest {
  @Test
  fun testAggregate() = runTest {
    val ctx = ExecutionEngineContext()
    val activity = ExecutionActivityImpl(ctx)
    val task = AggregationArgs(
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
      engine = ComputationEngine(
        type = ExecutionEngineType.JSON,
        version = "1.0",
      ),
      storage = ArtifactStorageSpec.InPlace
    )

    val result = activity.aggregate(task)
    assertEquals(result.targetCheckpoint.inplaceContent, "6")
  }
}
