import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.MaxDownloadSizeExceededException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.*
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class AgentStateByteLimitTest {
  @TempDir lateinit var tmp: Path

  @Test
  fun oversizedSubmissionFailsPermanentlyBeforeEngineAggregation() = runTest {
    val spec = ArtifactStorageSpec.Fs(tmp.resolve("storage"))
    createArtifactStorage(spec).use { storage ->
      val plan = storage.write("plan", byteArrayOf(1).inputStream())
      val state = storage.write("state", ByteArray(1025).inputStream())
      var aggregated = false
      val engine = object : ServerEngine {
        override suspend fun init(ctx: InitEngineContext) = error("unexpected init")
        override suspend fun prepare(ctx: PrepareEngineContext) = error("unexpected prepare")
        override suspend fun finalize(ctx: FinalizeEngineContext) = error("unexpected finalize")
        override suspend fun aggregate(ctx: AggregateEngineContext) { aggregated = true }
      }
      val factory = object : ServerEngineFactory {
        override suspend fun start() {}
        override fun create(type: ExecutionEngineType) = engine
        override fun close() {}
      }
      val work = tmp.resolve("work")
      ExecutionActivityImpl(factory, work, maxAgentStateBytes = 1024).use { activity ->
        val failure = assertThrows<ApplicationFailure> {
          activity.aggregate(AggregationArgs(
            taskId = "limit", iterationNumber = 0, plan = plan,
            agentStates = ArtifactGroupReference("", listOf(state)), aggrState = "result",
            engine = ComputationEngine(type = ExecutionEngineType.PYTORCH), storage = spec,
          ))
        }
        assertTrue(failure.isNonRetryable)
        assertEquals(MaxDownloadSizeExceededException::class.java.name, failure.type)
        assertFalse(aggregated)
        Files.walk(work.resolve("limit/aggregate")).use { paths ->
          assertFalse(paths.anyMatch { Files.isRegularFile(it) })
        }
      }
    }
  }
}
