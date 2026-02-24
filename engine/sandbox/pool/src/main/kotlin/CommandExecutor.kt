package org.jetbrains.ifed.engine.sandbox.pool

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.sandbox.CommandType
import org.jetbrains.ifed.sandbox.ExecuteRequest
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import com.google.protobuf.ByteString as ProtoByteString

interface ContextTransformer {
  fun source(src: String): String
  fun target(src: String): String
}

class CommandExecutor(
  @PublishedApi internal val workers: WorkerPool,
  @PublishedApi internal val engineType: ExecutionEngineType
) {
  companion object {
    @PublishedApi
    internal val log: Logger = LoggerFactory.getLogger(CommandExecutor::class.java)
  }

  suspend inline fun <reified T> run(
    commandType: CommandType,
    crossinline block: (ContextTransformer) -> T
  ) {
    log.debug("Scheduling command {}", commandType)
    val command = object : WorkerCommand {
      private val mapping: MutableMap<Path, Path> = mutableMapOf()

      @OptIn(ExperimentalSerializationApi::class)
      private inline fun <reified T> build(context: T): ExecuteRequest {
        log.debug("Building request for {} with context {}", commandType, context)
        val serializer = serializer<T>()
        val bytes = ProtoBuf.encodeToByteArray(serializer, context)
        return ExecuteRequest.newBuilder()
          .setEngineType(engineType.name)
          .setCommandType(commandType)
          .setPayload(ProtoByteString.copyFrom(bytes))
          .build()
      }

      override fun makeRequest(inputDir: Path, outputDir: Path): ExecuteRequest {
        log.debug("Creating request for command={} with inputDir={} and outputDir={}", commandType, inputDir, outputDir)
        Files.createDirectories(inputDir)
        Files.createDirectories(outputDir)

        val tx = object : ContextTransformer {
          override fun source(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = inputDir.resolve(srcPath.fileName)
            log.debug("Mapping source: {} to {}", src, dstPath)
            return Files.createLink(dstPath, srcPath).toString()
          }

          override fun target(src: String): String {
            val srcPath = Path.of(src)
            val dstPath = outputDir.resolve(srcPath.fileName)
            mapping[dstPath] = srcPath
            log.debug("Mapping target: {} to {}", src, dstPath)
            return dstPath.toString()
          }
        }

        return build(block(tx))
      }

      override fun done() {
        log.debug("Command {} finished", commandType)
        mapping
          .filter { (dstPath, _) -> Files.exists(dstPath) }
          .forEach { (dstPath, srcPath) -> Files.createLink(srcPath, dstPath) }
      }
    }

    workers.post(command)
  }
}
