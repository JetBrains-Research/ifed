import java.nio.file.Path

class WorkerPaths(private val baseDir: Path) {
  fun workDir(workerId: String): Path = baseDir.resolve(workerId)
  fun inputDir(workerId: String): Path = workDir(workerId).resolve("input")
  fun outputDir(workerId: String): Path = workDir(workerId).resolve("output")
  fun socketPath(workerId: String): Path = workDir(workerId).resolve("worker.sock")
}
