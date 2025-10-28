import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.aggregator.core.AggregationActivityImpl
import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AggregationActivityTest {
    @Test
    fun testInplaceJsonMessages() = runTest {
        val ctx = AggregationEngineContext()
        val activity = AggregationActivityImpl(ctx)
        val task = AggregationTask(
            plan = ArtifactReference.inplaceText("""{"agg": "sum"}"""),
            sourceCheckpoints = ArtifactGroupReference(
                dir = "/sources",
                refs = listOf(
                    ArtifactReference.inplaceText("1"),
                    ArtifactReference.inplaceText("2"),
                    ArtifactReference.inplaceText("3"),
                )
            ),
            targetCheckpoint = ArtifactReference(
                "/target",
            ),
            engine = ComputationEngine(
                type = ComputationEngineType.JSON,
                version = "1.0",
            ),
            storage = ArtifactStorageSpec.InPlace
        )

        val result = activity.aggregate(task)
        assertEquals(result.targetCheckpoint.inplaceContent?.decodeToString(), "6")
    }
}