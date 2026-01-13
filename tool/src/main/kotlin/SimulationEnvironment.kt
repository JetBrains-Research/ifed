package org.jetbrains.ifed.tool

import org.jetbrains.ifed.agent.hive.parseAgents
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.StorageConfig
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

// todo: move to sep file
class SimulationEnvironment(agentsConfig: Path) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(Simulator::class.java)
  }

  private val workDir = Files.createTempDirectory("ifed-simulator-")
  override val driver = Simulator(workDir, parseAgents(agentsConfig.toFile()))
  private val storage: ArtifactStorageSpec = ArtifactStorageSpec.Fs(workDir)
  override val storageConfig: StorageConfig = StorageConfig(
    internal = storage,
    external = storage
  )
  override val wait: Boolean = true

  override fun start() {
    log.info("Start simulation")
    driver.start()
  }

  override fun close() {
    driver.close()
    workDir.toFile().deleteRecursively()
  }
}
