import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Paths
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>) {
  // todo: suicide if parent dead
  val log = LoggerFactory.getLogger("SandboxWorker::class.java")
  log.info("Starting sandbox worker")
  val parser = ArgParser("sandbox-worker")
  val workDirArg by parser.option(
    ArgType.String,
    fullName = "work-dir",
    shortName = "w",
    description = "Working directory for sandbox operations (required)"
  ).required()

  parser.parse(args)
  val workDir = Paths.get(workDirArg)
  val core = CoreWorkerRuntime(workDir)
  Runtime.getRuntime().addShutdownHook(Thread { runBlocking { core.stop() } })

  try {
    core.start()
    core.wait()
  } catch (e: Exception) {
    log.error("Failed to start sandbox worker: ${e.message}", e)
    exitProcess(1)
  } finally {
    core.stop()
  }
}
