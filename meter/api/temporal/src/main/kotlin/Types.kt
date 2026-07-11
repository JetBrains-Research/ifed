package org.jetbrains.ifed.meter.api.temporal

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg

@NoArg
data class MetricsArgs(
  val bundleArtifact: ArtifactReference,
  val storage: ArtifactStorageSpec,
  val step: Long,
  // Server phase that produced this bundle; distinguishes same-step pushes for retry-dedup.
  val slot: String,
  val project: String,
  val runName: String,
  val backend: String,
)

@NoArg
data class FinishArgs(
  val project: String,
  val runName: String,
  val backend: String,
)
