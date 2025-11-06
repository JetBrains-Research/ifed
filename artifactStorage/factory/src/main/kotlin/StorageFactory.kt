package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageRoot
import org.jetbrains.ifed.artifactStorage.gcp.client.GcsBucket

fun createArtifactStorage(spec: ArtifactStorageRoot): ArtifactStorage {
    val storage = when (spec) {
        is ArtifactStorageRoot.InPlace -> InplaceStorge()
        is ArtifactStorageRoot.Gcs -> GcsBucket(spec)
        is ArtifactStorageRoot.File -> FileStorage(spec)
    }

    return ChecksumAwareStorage(storage)
}