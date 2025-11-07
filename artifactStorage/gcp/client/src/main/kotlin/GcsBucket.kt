package org.jetbrains.ifed.artifactStorage.gcp.client

import com.google.cloud.NoCredentials
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType

class GcsBucket(private val spec: ArtifactStorageType.Gcs) : ArtifactStorage {
    private val storage: Storage

    init {
        val options = StorageOptions.newBuilder().setProjectId(spec.projectId)
        if (spec.emulatorEndpoint != null) {
            options
                .setHost(spec.emulatorEndpoint)
                .setCredentials(NoCredentials.getInstance())
        }

        storage = options.build().service
    }

    override suspend fun read(ref: ArtifactReference): ByteString {
        val blobName = "${spec.prefix}/${ref.path}"
        val blobId = BlobId.of(spec.bucketName, blobName)
        val blob = storage.get(blobId)
            ?: throw NoSuchElementException("Artifact '$blobName' not found in bucket '${spec.bucketName}'")

        return ByteString(blob.getContent())
    }

    override suspend fun write(path: String, content: ByteString): ArtifactReference {
        val blobName = "${spec.prefix}/${path}"
        val blobId = BlobId.of(spec.bucketName, blobName)
        val blobInfo = BlobInfo.newBuilder(blobId).build()
        storage.create(blobInfo, content.toByteArray())
        return ArtifactReference(path = path)
    }
}