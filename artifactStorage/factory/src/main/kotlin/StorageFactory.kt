package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsBucket

fun createArtifactStorage(spec: ArtifactStorageType): ArtifactStorage {
    val storage = when (spec) {
        is ArtifactStorageType.InPlace -> InplaceStorge()
        is ArtifactStorageType.Gcs -> GcsBucket(spec)
        is ArtifactStorageType.File -> FileStorage(spec)
    }

    return ChecksumAwareStorage(storage)
}