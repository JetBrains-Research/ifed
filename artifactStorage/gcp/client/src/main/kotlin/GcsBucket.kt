package org.jetbrains.ifed.artifactStorage.gcp.client

import com.google.auth.oauth2.ServiceAccountCredentials
import com.google.cloud.NoCredentials
import com.google.cloud.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.*
import org.jetbrains.ifed.artifactStorage.factory.StorageProvider
import org.jetbrains.ifed.artifactStorage.factory.StorageRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit

object GcsStorageProvider : StorageProvider<ArtifactStorageSpec.Gcs> {
  override fun create(spec: ArtifactStorageSpec.Gcs, mirror: String?) = GcsBucket(spec, mirror)

  fun register() {
    StorageRegistry.register(ArtifactStorageSpec.Gcs::class.java, this)
  }
}

class GcsBucket(spec: ArtifactStorageSpec.Gcs, mirror: String? = null) : ArtifactStorage {
  companion object {
    val log: Logger = LoggerFactory.getLogger(GcsBucket::class.java)
  }

  override val accessStorage = ArtifactStorageSpec.Http
  private val storage: Storage
  private val storageSpec = spec.copy(endpoint = mirror ?: spec.endpoint)
  private val signOptions: MutableList<Storage.SignUrlOption>

  init {
    val options = StorageOptions.newBuilder().setProjectId(storageSpec.projectId)
    signOptions = mutableListOf(
      Storage.SignUrlOption.httpMethod(HttpMethod.PUT),
      Storage.SignUrlOption.withV4Signature(),
      Storage.SignUrlOption.withPathStyle()
    )

    if (storageSpec.endpoint != GOOGLE_CLOUD_STORAGE_URL) {
      options
        .setHost(storageSpec.endpoint)
        .setCredentials(NoCredentials.getInstance())

      val stream = javaClass.classLoader.getResourceAsStream("gcs-emulator-service-account.json")
        ?: throw IllegalStateException("GCS emulator service account not found in resources")
      val creds = ServiceAccountCredentials.fromStream(stream)
      signOptions.addAll(
        listOf(
          Storage.SignUrlOption.withHostName(storageSpec.endpoint),
          Storage.SignUrlOption.signWith(creds)
        )
      )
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
    return ArtifactReference(path = path, checksum = "")
  }

  override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
    // todo: support signed URLs
    val host = storageSpec.endpoint
    val path = resolveAbsolute(ref.path)
    val objectPath = URLEncoder.encode(path, StandardCharsets.UTF_8)
    return ArtifactReadAccess(
      type = ArtifactAccessType.URL,
      uri = URI("$host/download/storage/v1/b/${storageSpec.bucketName}/o/$objectPath").toString(),
      checksum = "" // todo: iml
    )
  }

  override suspend fun writeAccess(path: String, duration: Duration): String {
    val blobName = resolveAbsolute(path)
    val blobInfo = BlobInfo.newBuilder(BlobId.of(storageSpec.bucketName, blobName)).build()
    val url = withContext(Dispatchers.IO) {
      storage.signUrl(
        blobInfo,
        duration.toMinutes(),
        TimeUnit.MINUTES,
        *signOptions.toTypedArray()
      )
    }

    return url.toString()
  }

  private fun resolveAbsolute(path: String): String {
    val prefix = storageSpec.prefix
    return if (prefix.isEmpty()) path else "$prefix/$path"
  }
}
