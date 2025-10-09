package org.jetbrains.ifed.objectStorage.gcp.client

import com.google.cloud.NoCredentials
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.api.proto.ObjectReference
import org.jetbrains.ifed.objectStorage.api.proto.objectReference

class GcpBucket(
    projectId: String,
    endpoint: String?,
    private val bucketName: String,
    private val prefix: String
) : ObjectStorage {
    private val storage: Storage

    init {
        val options = StorageOptions.newBuilder().setProjectId(projectId)
        if (endpoint != null) {
            options
                .setHost(endpoint)
                .setCredentials(NoCredentials.getInstance())
        }

        storage = options.build().service
    }

    override suspend fun read(ref: ObjectReference): ByteString {
        val blobName = "$prefix/${ref.path}"
        val blobId = BlobId.of(bucketName, blobName)
        val blob = storage.get(blobId)
        return ByteString(blob.getContent())
    }

    override suspend fun write(path: String, content: ByteString): ObjectReference {
        val blobName = "$prefix/${path}"
        val blobId = BlobId.of(bucketName, blobName)
        val blobInfo = BlobInfo.newBuilder(blobId).build()
        storage.create(blobInfo, content.toByteArray())
        return objectReference { this.path = path }
    }
}