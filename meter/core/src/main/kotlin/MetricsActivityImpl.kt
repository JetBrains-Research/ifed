package org.jetbrains.ifed.meter.core

import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.MaxDownloadSizeExceededException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsStorageProvider
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_BUNDLE_BYTES
import org.jetbrains.ifed.meter.api.temporal.FinishArgs
import org.jetbrains.ifed.meter.api.temporal.MetricsActivity
import org.jetbrains.ifed.meter.api.temporal.MetricsArgs
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class MetricsActivityImpl(
  private val backends: Map<String, MetricsBackend>,
  private val tmpDir: Path,
) : MetricsActivity, AutoCloseable {
  private val log = LoggerFactory.getLogger(MetricsActivityImpl::class.java)
  private val storageCache = ConcurrentHashMap<ArtifactStorageSpec, ArtifactStorage>()

  init {
    GcsStorageProvider.register()
  }

  private fun getStorage(spec: ArtifactStorageSpec): ArtifactStorage =
    storageCache.computeIfAbsent(spec) { createArtifactStorage(it) }

  override fun push(args: MetricsArgs) = runBlocking(Dispatchers.IO) {
    log.debug("Logging metrics: run={} step={}", args.runName, args.step)
    Files.createDirectories(tmpDir)
    val bundle = Files.createTempFile(tmpDir, "metrics-", ".json")
    try {
      val storage = getStorage(args.storage)
      try {
        storage.download(args.bundleArtifact, bundle, MAX_BUNDLE_BYTES)
      } catch (e: MaxDownloadSizeExceededException) {
        throw ApplicationFailure.newNonRetryableFailure(e.message, "OversizedBundle")
      }
      val backend = backends[args.backend]
        ?: throw ApplicationFailure.newNonRetryableFailure(
          "unknown metrics backend: ${args.backend}", "UnknownBackend"
        )
      try {
        backend.push(args.project, args.runName, args.step, args.slot, bundle)
      } catch (e: MetricsValidationException) {
        throw ApplicationFailure.newNonRetryableFailure(e.message, "InvalidBundle")
      }
    } finally {
      try {
        Files.deleteIfExists(bundle)
      } catch (e: IOException) {
        log.warn("Failed to delete temp bundle {}: {}", bundle, e.message)
      }
    }
  }

  override fun finish(args: FinishArgs) {
    log.debug("Finishing run: run={}", args.runName)
    val backend = backends[args.backend]
      ?: throw ApplicationFailure.newNonRetryableFailure(
        "unknown metrics backend: ${args.backend}", "UnknownBackend"
      )
    backend.finish(args.project, args.runName)
  }

  override fun close() {
    storageCache.values.forEach { it.close() }
    storageCache.clear()
  }
}
