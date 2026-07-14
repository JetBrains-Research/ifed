package org.jetbrains.ifed.driver.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.driver.api.temporal.RoundCatalogActivity
import org.jetbrains.ifed.driver.api.temporal.WriteFinalArgs
import org.jetbrains.ifed.driver.api.temporal.WriteRoundArgs
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes the durable round/final manifests to artifact storage. Runs as a driver-task-queue
 * activity so all IO and clock use stay outside the deterministic workflow. Writes are idempotent
 * by construction (a fixed object path per (taskId, round)), so Temporal activity retries simply
 * overwrite the same object.
 */
class RoundCatalogActivityImpl : RoundCatalogActivity, AutoCloseable {
  private val mapper = jsonMapper()
  private val storages = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()

  init {
    GcsStorageProvider.register()
  }

  private fun storage(spec: ArtifactStorageSpec): ArtifactStorage =
    storages.computeIfAbsent(spec) { createArtifactStorage(it) }

  override fun writeRound(args: WriteRoundArgs) = runBlocking(Dispatchers.IO) {
    val m = args.manifest
    val bytes = mapper.writeValueAsBytes(m)
    storage(args.storage).write("tasks/${m.taskId}/rounds/${m.round}.json", bytes.inputStream())
    Unit
  }

  override fun writeFinal(args: WriteFinalArgs) = runBlocking(Dispatchers.IO) {
    val m = args.manifest
    val bytes = mapper.writeValueAsBytes(m)
    storage(args.storage).write("tasks/${m.taskId}/final.json", bytes.inputStream())
    Unit
  }

  override fun close() {
    storages.values.forEach { it.close() }
    storages.clear()
  }
}
