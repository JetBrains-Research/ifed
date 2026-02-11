import kotlinx.coroutines.runBlocking
import java.nio.file.Path

interface WorkerRuntime : AutoCloseable {
  val workerId: String

  /// @return path to a socket file
  suspend fun start(): Path
  suspend fun stop()
  suspend fun wait()
  fun alive(): Boolean

  override fun close() = runBlocking { stop() }
}

interface WorkerRuntimeFactory {
  fun create(): WorkerRuntime
}
