package org.jetbrains.ifed.objectStorage.factory

import org.jetbrains.ifed.objectStorage.api.ArtifactStorage
import org.jetbrains.ifed.objectStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.objectStorage.gcp.client.GcsBucket


fun createArtifactStorage(spec: ArtifactStorageSpec): ArtifactStorage {
    val storage = when (spec) {
        is ArtifactStorageSpec.InPlace -> InplaceStorge(spec)
        is ArtifactStorageSpec.Gcs -> GcsBucket(spec)
        is ArtifactStorageSpec.File -> FileStorage(spec)
    }

    return ChecksumAwareStorage(storage)
}