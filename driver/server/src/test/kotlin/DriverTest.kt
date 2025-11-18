import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.driver.service.DriverContext
import org.jetbrains.ifed.driver.service.DriverService
import org.jetbrains.ifed.executor.service.ExecutorContext
import org.jetbrains.ifed.executor.service.ExecutorService
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.nio.file.Paths

@Testcontainers
class DriverTest {
  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

  @Container
  val temporal: TemporalServer = TemporalServer(rootDir)

  @Container
  val gcs = StorageEmulator("test-project", "test-bucket", rootDir)

  lateinit var driver: DriverService
  lateinit var assigner: AssignerService
  lateinit var executor: ExecutorService
  lateinit var storage: ArtifactStorage

  @OptIn(ExperimentalSerializationApi::class)
  @BeforeEach
  fun setUp() {
    storage = gcs.storage()
    driver = DriverService(DriverContext(temporalEndpoint = temporal.endpoint)).also { it.start() }
    executor = ExecutorService(ExecutorContext(temporalEndpoint = temporal.endpoint)).also { it.start() }
    assigner = AssignerService(
      AssignerContext(
        temporalEndpoint = temporal.endpoint,
        protocol = FederatedProtocolContext(
          agentCallbackEndpoint = "http://localhost:9000",
          storageMirrorAgent = "http://localhost:9001",
        )
      )
    ).also { it.start() }
  }

  @AfterEach
  fun tearDown() {
    assigner.close()
    executor.close()
    driver.close()
  }

  @Test
  fun testSimple() = runTest {
    val agentData = resource("input/agent-hive")
    // todo: set only one iteration
    val agents = AgentHive(assigner.port(), gcs.endpoint, agentData, rootDir)
    agents.start()
    delay(10000)
    agents.stop()
  }

  fun resource(path: String): Path = Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
    "Resource not found: $path"
  }.toURI())
}
