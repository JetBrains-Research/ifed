import kotlinx.cli.ArgParser
import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.required
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.slf4j.LoggerFactory
import java.nio.file.Paths
import kotlin.system.exitProcess

@OptIn(ExperimentalCli::class)
suspend fun main(args: Array<String>): Unit = coroutineScope {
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
