import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import java.nio.file.Files
import java.nio.file.Path
import com.google.protobuf.ByteString as ProtoByteString

// todo: move to sandbox/proxy
interface ContextTransformer {
  fun inn(src: String): String
  fun out(src: String): String
}

class CommandExecutor(val scheduler: WorkerPool, val engineType: org.jetbrains.ifed.engine.api.common.ExecutionEngineType) {
  suspend inline fun <reified T> run(
    commandType: CommandType,
    crossinline block: (ContextTransformer) -> T
  ) {
    val command = object : WorkerCommand {
      private val mapping: MutableMap<Path, Path> = mutableMapOf()

      @OptIn(ExperimentalSerializationApi::class)
      private inline fun <reified T> build(context: T): ExecuteRequest {
        val serializer = serializer<T>()
        val bytes = ProtoBuf.encodeToByteArray(serializer, context)
        return ExecuteRequest.newBuilder()
          .setEngineType(engineType.name)
          .setCommandType(commandType)
          .setPayload(ProtoByteString.copyFrom(bytes))
          .build()
      }

      override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
        Files.createDirectories(inputDir)
        Files.createDirectories(outputDir)

        val tx = object : ContextTransformer {
          override fun inn(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = inputDir.resolve(srcPath.fileName)
            return Files.createLink(dstPath, srcPath).toString()
          }

          override fun out(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = outputDir.resolve(srcPath.fileName)
            mapping[dstPath] = srcPath
            return dstPath.toString()
          }
        }

        return build(block(tx))
      }

      override fun done() = mapping
        .filter { (dstPath, _) -> Files.exists(dstPath) }
        .forEach { (dstPath, srcPath) -> Files.createLink(srcPath, dstPath) }
    }

    scheduler.post(command)
  }
}
