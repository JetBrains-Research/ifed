package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsBucket

fun createArtifactStorage(spec: ArtifactStorageSpec, mirror: String? = null): ArtifactStorage {
  val storage = when (spec) {
    is ArtifactStorageSpec.InPath -> InPathStorge()
    is ArtifactStorageSpec.Gcs -> GcsBucket(spec, mirror)
    is ArtifactStorageSpec.Fs -> FileStorage(spec)
    else -> throw IllegalArgumentException("Unknown storage type: $spec")
  }

  return ChecksumAwareStorage(storage)
}
