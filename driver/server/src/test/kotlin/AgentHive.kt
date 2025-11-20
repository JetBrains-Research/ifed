import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.ImageFromDockerfile
import java.nio.file.Path
import java.time.Duration

class AgentHive(
  assignerPort: Int,
  storageEndpoint: String,
  populationBaseDir: Path,
  rootDir: Path
) : GenericContainer<AgentHive>(
  ImageFromDockerfile("ifed-agent-hive:local", false)
    .withDockerfile(rootDir.resolve("agent/hive/Dockerfile"))
) {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHive::class.java)
  }

  init {
    withEnv("ASSIGNER_ENDPOINT", "host.docker.internal:$assignerPort")
    withEnv("ARTIFACT_STORAGE_ENDPOINT", storageEndpoint)
    withEnv("POPULATION_BASE_DIR", populationBaseDir.toString())
    withStartupTimeout(Duration.ofMinutes(3))
    withLogConsumer {
      val line = it.utf8String.trimEnd()
      log.info("[DOCKER] $line")
    }
  }
}
