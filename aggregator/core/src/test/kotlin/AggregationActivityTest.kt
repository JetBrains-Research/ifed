import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.aggregator.api.AggregationTask
import org.jetbrains.ifed.aggregator.core.AggregationActivityImpl
import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactContentEncoding
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

fun ArtifactReference.Companion.inplace(text: String) = ArtifactReference(
    path = "",
    inplaceContent = text.encodeToByteString()
)

class AggregationActivityTest {
    @Test
    fun testInplaceJsonMessages() = runTest {
        val ctx = AggregationEngineContext()
        val activity = AggregationActivityImpl(ctx)
        val task = AggregationTask(
            plan = ArtifactReference.inplace("""{"agg": "sum"}"""),
            sourceCheckpoints = ArtifactGroupReference(
                dir = "/sources",
                refs = listOf(
                    ArtifactReference.inplace("1"),
                    ArtifactReference.inplace("2"),
                    ArtifactReference.inplace("3"),
                )
            ),
            targetCheckpoint = ArtifactReference(
                "/target",
            ),
            engine = ComputationEngine(
                type = ComputationEngineType.JSON,
                version = "1.0",
            ),
            storage = ArtifactStorageSpec.InPlace(encoding = ArtifactContentEncoding.UTF8)
        )

        val result = activity.aggregate(task)
        assertEquals(result.targetCheckpoint.inplaceContent?.decodeToString(), "6")
    }
}