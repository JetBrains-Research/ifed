package org.jetbrains.ifed.agent.hive

import kotlinx.coroutines.*
import org.jetbrains.ifed.agent.core.*
import org.jetbrains.ifed.assigner.client.AssignerClient
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.population.Version
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class AgentHiveControl(val v2Support: Boolean) {
  companion object {
    val log: Logger = LoggerFactory.getLogger(AgentHiveControl::class.java)
  }

  val cancelWait = CompletableDeferred<Unit>()
  val runningJobs = mutableListOf<Job>()
  val scope = CoroutineScope(Dispatchers.Default)

  suspend fun downloadBinary(version: String, target: Path) {
    val fetchCtx = AgentFetchContext(
      version = version,
      checksum = emptyMap(),
      validateChecksum = false,
      repoUrl = "https://packages.jetbrains.team/files/p/fed/fedor/agent",
      target = target.toAbsolutePath(),
    )

    val agentFile = AgentFetcherV1(fetchCtx).fetch()
    log.info("Agent binary fetched: $agentFile")
  }

  fun prepareRuntimes(
    serverEndpoint: String,
    populationDir: Path,
    agentPath: Path,
    sslCertificate: String? = null,
    apiKey: String? = null,
    tmpDir: Path? = null,
  ): List<AgentRuntime> {
    return populationsFrom(populationDir).map {
      val populationName = populationDir.relativize(it).parent.toString()
      Pair(populationName, it)
    }.flatMap { (populationName, populationDir) ->
      Files.newDirectoryStream(populationDir).use { agentDirs ->
        agentDirs
          .filter { Files.isDirectory(it) }
          .map { Pair(populationName, it) }
      }
    }.map { (populationName, agentDir) ->
      val writeDir =
        if (tmpDir != null) tmpDir.resolve(populationName).resolve(agentDir.fileName)
        else agentDir
      val baseDir = writeDir.resolve("base").also { Files.createDirectories(it) }
      val cacheDir = writeDir.resolve("cache").also { Files.createDirectories(it) }
      val appDir = agentDir.resolve("apps").also { require(Files.exists(it) && Files.isDirectory(it)) }
      val version = agentDir.resolve("version").toFile().readText().trim().also { require(it.isNotEmpty()) }
      if (v2Support) {
        createAgentRuntimeV2(populationName, version, appDir, serverEndpoint, cacheDir)
      } else {
        createAgentRuntimeV1(
          agentPath, populationName, version, appDir, serverEndpoint, sslCertificate,
          apiKey, baseDir, cacheDir
        )
      }
    }
  }

  fun runAll(agents: List<AgentRuntime>) {
    log.info("Agent hive contains ${agents.size} agents")
    agents.forEach { agent ->
      runningJobs.add(scope.launch {
        agent.start()
        var status = agent.status().withOutput(log)
        while (status.alive && cancelWait.isActive) {
          delay(1000)
          status = agent.status().withOutput(log)
        }

        agent.stop().withOutput(log)
      })
    }
  }

  fun stop() {
    cancelWait.complete(Unit)
  }

  suspend fun wait() {
    runningJobs.joinAll()
  }

  private fun populationsFrom(baseDir: Path): List<Path> {
    if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
      return emptyList()
    }

    if (baseDir.fileName.toString() == "agents") {
      return listOf(baseDir)
    }

    return Files.newDirectoryStream(baseDir).use { children ->
      children.asSequence()
        .filter { Files.isDirectory(it) }
        .flatMap { populationsFrom(it) }
        .toList()
    }
  }

  private fun createAppDatasets(appDir: Path): List<AppDatasetDir> {
    val appDatasets = mutableListOf<AppDatasetDir>()
    Files.newDirectoryStream(appDir).use { appDirs ->
      appDirs.forEach { appDir -> appDatasets.add(AppDatasetDir(appDir.fileName.toString(), appDir)) }
    }

    return appDatasets
  }

  private fun createAgentRuntimeV1(
    agentPath: Path,
    populationName: String,
    version: String,
    appDir: Path,
    serverEndpoint: String,
    sslCertificate: String?,
    apiKey: String?,
    baseDir: Path,
    cacheDir: Path
  ): AgentRuntime {
    val ctx = AgentRuntimeContext(
      agentExe = agentPath,
      appDatasetDirs = createAppDatasets(appDir),
      serverEndpoint = serverEndpoint,
      serverSslCertificate = sslCertificate ?: "",
      serverApiKey = apiKey ?: "",
      population = populationName,
      buildNumber = version,
      checksum = "",
      rounds = null,
      checksumValidation = false,
      baseDir = baseDir,
      cacheDir = cacheDir,
      logLevel = 0,
    )

    log.debug("Agent context: {}", ctx)
    return AgentRuntimeV1(ctx)
  }

  private fun createAgentRuntimeV2(
    populationName: String,
    version: String,
    appDir: Path,
    serverEndpoint: String,
    cacheDir: Path
  ): AgentRuntime {
    val assigner = AssignerClient(serverEndpoint)
    val datasets = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(appDir, 100))
    val executor = TaskExecutor(cacheDir.resolve("executor"), datasets)
    val history = TaskHistory()
    val supervisor = SystemSupervisorNoOp()
    val ctx = AgentRuntimeV2Context(
      population = populationName,
      version = Version.parse(version),
      retryDelay = Duration.ofSeconds(10)
    )

    return AgentRuntimeV2(ctx, assigner, executor, history, datasets, supervisor)
  }
}
