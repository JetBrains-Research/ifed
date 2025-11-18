package org.jetbrains.ifed.artifactStorage.gcp.client

import com.google.cloud.NoCredentials
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class GcsBucket(spec: ArtifactStorageSpec.Gcs, mirror: String? = null) : ArtifactStorage {
  companion object {
    val log: Logger = LoggerFactory.getLogger(GcsBucket::class.java)
  }

  private val storage: Storage
  private val storageSpec = spec.copy(endpoint = mirror ?: spec.endpoint)

  init {
    log.debug("Initializing GCS bucket with spec: {}", storageSpec)
    val options = StorageOptions.newBuilder().setProjectId(storageSpec.projectId)
    if (storageSpec.endpoint != GOOGLE_CLOUD_STORAGE_URL) {
      options
        .setHost(storageSpec.endpoint)
        .setCredentials(NoCredentials.getInstance())
    }

    storage = options.build().service
  }

  override suspend fun read(ref: ArtifactReference): ByteString {
    val blobName = "${storageSpec.prefix}/${ref.path}"
    val blobId = BlobId.of(storageSpec.bucketName, blobName)
    val blob = storage.get(blobId)
      ?: throw NoSuchElementException("Artifact '$blobName' not found in bucket '${storageSpec.bucketName}'")

    return ByteString(blob.getContent())
  }

  override suspend fun write(path: String, content: ByteString): ArtifactReference {
    val blobName = "${storageSpec.prefix}/${path}"
    val blobId = BlobId.of(storageSpec.bucketName, blobName)
    val blobInfo = BlobInfo.newBuilder(blobId).build()
    storage.create(blobInfo, content.toByteArray())
    return ArtifactReference(path = path)
  }

  override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
    // todo: support signed URLs
    val host = storageSpec.endpoint
    val path = getPath(ref)
    val objectPath = URLEncoder.encode(path, StandardCharsets.UTF_8)
    return ArtifactReadAccess(
      type = ArtifactReadAccessType.URL,
      target = URI("$host/download/storage/v1/b/${storageSpec.bucketName}/o/$objectPath").toString()
    )
  }

  override fun writeAccess(ref: ArtifactReference): ArtifactWriteAccess {
    val host = storageSpec.endpoint
    return ArtifactWriteAccess(
      prefix = URI("$host/upload/storage/v1/b/${storageSpec.bucketName}/o").toString(),
      resource = getPath(ref)
    )
  }

  private fun getPath(ref: ArtifactReference): String {
    val prefix = storageSpec.prefix
    return if (prefix.isEmpty()) ref.path else "$prefix/${ref.path}"
  }
}
