package org.jetbrains.ifed.artifactStorage.gcp.client

import com.google.cloud.NoCredentials
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.*
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class GcsBucket(spec: ArtifactStorageSpec.Gcs, mirror: String? = null) : ArtifactStorage {
  private val storage: Storage
  private val spec = spec.copy(endpoint = mirror ?: spec.endpoint)

  init {
    val options = StorageOptions.newBuilder().setProjectId(spec.projectId)
    if (spec.endpoint != GOOGLE_CLOUD_STORAGE_URL) {
      options
        .setHost(spec.endpoint)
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

  override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
    // todo: support signed URLs
    val host = spec.endpoint ?: "https://storage.googleapis.com"
    val prefix = spec.prefix ?: ""
    val objectPath = URLEncoder.encode("$prefix/${ref.path}", StandardCharsets.UTF_8)
    return ArtifactReadAccess(
      type = ArtifactReadAccessType.URL,
      target = URI("$host/download/storage/v1/b/${spec.bucketName}/o/$objectPath").toString()
    )
  }

  override fun writeAccess(ref: ArtifactReference): ArtifactWriteAccess {
    val host = spec.endpoint ?: "https://storage.googleapis.com"
    return ArtifactWriteAccess(
      prefix = URI("$host/upload/storage/v1/b/${spec.bucketName}/o").toString(),
      resource = "${spec.prefix}/${ref.path}"
    )
  }
}
