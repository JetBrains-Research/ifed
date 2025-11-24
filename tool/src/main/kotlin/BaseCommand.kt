package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.cli.default
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.driver.client.DriverClient

@OptIn(ExperimentalCli::class)
abstract class BaseCommand(name: String, description: String) : Subcommand(name, description) {
  val dev by option(ArgType.Boolean, fullName = "dev", description = "Run in development mode").default(false)
  val docker by option(ArgType.Boolean, fullName = "docker", description = "Run in docker mode").default(false)
  private val driverEndpoint by option(
    ArgType.String,
    fullName = "driver",
    description = "Driver service endpoint"
  )

  private val gcsEndpoint by option(
    ArgType.String,
    fullName = "gcs",
    description = "Google Cloud Storage endpoint"
  )

  val bucket by option(ArgType.String, fullName = "bucket", description = "GCS bucket name").default("test-bucket")
  val project by option(ArgType.String, fullName = "project", description = "GCP project ID").default("test-project")

  val driver by lazy {
    val endpoint =
      if (dev) "http://localhost:55004"
      else if (docker) "http://localhost:50004"
      else requireNotNull(driverEndpoint) { "Driver endpoint is required" }
    DriverClient(endpoint)
  }

  val storageSpec by lazy {
    val gcs =
      if (dev || docker) "http://localhost:50003"
      else requireNotNull(gcsEndpoint) { "GCS endpoint is required" }

    ArtifactStorageSpec.Gcs(
      projectId = project,
      endpoint = gcs,
      bucketName = bucket,
      prefix = "",
    )
  }

  val storage by lazy { createArtifactStorage(storageSpec) }
}
