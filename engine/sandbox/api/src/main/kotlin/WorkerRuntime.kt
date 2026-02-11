import kotlinx.coroutines.runBlocking
import java.nio.file.Path

interface WorkerRuntime : AutoCloseable {
  /// @return path to a socket file
  suspend fun start(): Path
  suspend fun stop()
  suspend fun wait()
  suspend fun alive(): Boolean

  override fun close() = runBlocking { stop() }
}
