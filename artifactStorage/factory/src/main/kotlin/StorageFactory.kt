package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsBucket


fun createArtifactStorage(spec: ArtifactStorageSpec): ArtifactStorage {
    val storage = when (spec) {
        is ArtifactStorageSpec.InPlace -> InplaceStorge(spec)
        is ArtifactStorageSpec.Gcs -> GcsBucket(spec)
        is ArtifactStorageSpec.File -> FileStorage(spec)
    }

    return ChecksumAwareStorage(storage)
}