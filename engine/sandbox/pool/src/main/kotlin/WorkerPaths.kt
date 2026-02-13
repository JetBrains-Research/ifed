import java.nio.file.Path

class WorkerPaths(private val baseDir: Path) {
  fun workDir(workerId: String): Path = baseDir.resolve(workerId)
  fun inputDir(workerId: String): Path = workDir(workerId).resolve("input")
  fun outputDir(workerId: String): Path = workDir(workerId).resolve("output")
  // Use a shorter socket path to avoid hitting Unix domain socket path length limits (103-108 chars)
  fun socketPath(workerId: String): Path = baseDir.resolve("$workerId.sock")
}
