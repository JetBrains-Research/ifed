import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
  val log = LoggerFactory.getLogger("SandboxWorker::class.java")
  log.info("Starting sandbox worker")
  val parser = ArgParser("sandbox-worker")
  val workDir by parser.option(
    ArgType.String,
    fullName = "work-dir",
    description = "Working directory for sandbox operations (required)"
  ).required()

  val socketPath by parser.option(
    ArgType.String,
    fullName = "socket",
    description = "Unix domain socket path"
  ).required()

  val workerId by parser.option(
    ArgType.String,
    fullName = "id",
    description = "Worker ID"
  ).required()

  parser.parse(args)
  val workDirPath = Path.of(workDir)
  require(Files.isDirectory(workDirPath)) { "Work directory '$workDirPath' does not exist or is not a directory" }
  val service = EngineService(workDirPath)
  val core = CoreWorkerRuntime(Path.of(socketPath), workerId, service)
  val shutdown = CompletableDeferred<Unit>()
  Runtime.getRuntime().addShutdownHook(Thread { shutdown.complete(Unit) })
  try {
    core.start()
    val waiting = async { core.wait() }
    select {
      shutdown.onAwait { waiting.cancel() }
      waiting.onJoin { }
    }
  } catch (e: Exception) {
    log.error("Failed to start sandbox worker: ${e.message}", e)
    exitProcess(1)
  } finally {
    core.stop()
  }
}
