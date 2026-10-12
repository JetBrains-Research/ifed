package org.jetbrains.ifed.artifactStorage.gcp.client

import com.google.auth.ServiceAccountSigner
import com.google.cloud.NoCredentials
import com.google.cloud.storage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactPaths
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.StorageStatus
import org.jetbrains.ifed.artifactStorage.api.RemoteStorageFailure
import org.jetbrains.ifed.artifactStorage.factory.GOOGLE_CLOUD_STORAGE_URL
import org.jetbrains.ifed.artifactStorage.factory.StorageProvider
import org.jetbrains.ifed.artifactStorage.factory.StorageRegistry
import org.jetbrains.ifed.common.std.RetryableFailure
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.channels.Channels
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Duration
import java.util.concurrent.TimeUnit

class GcsStorageException(override val statusCode: Int?, message: String, cause: Throwable?)
  : IOException(message, cause), RetryableFailure, RemoteStorageFailure {
  // no status means the call never reached GCS
  override val transient get() = statusCode == null || statusCode in StorageStatus.RETRIABLE
}

object GcsStorageProvider : StorageProvider<ArtifactStorageSpec.Gcs> {
  override fun create(spec: ArtifactStorageSpec.Gcs) = GcsBucket(spec)

  fun register() {
    StorageRegistry.register(ArtifactStorageSpec.Gcs::class.java, this)
  }
}

class GcsBucket(private val spec: ArtifactStorageSpec.Gcs) : ArtifactStorage {
  companion object {
    val log: Logger = LoggerFactory.getLogger(GcsBucket::class.java)
    private val emulatorSigner: ServiceAccountSigner by lazy {
      val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
      object : ServiceAccountSigner {
        override fun getAccount() = "ifed-emulator@example.invalid"

        override fun sign(bytes: ByteArray): ByteArray = Signature.getInstance("SHA256withRSA").run {
          initSign(keyPair.private)
          update(bytes)
          sign()
        }
      }
    }
  }

  override val accessStorage = ArtifactStorageSpec.Http(spec.endpoint)
  private val storage: Storage
  private val baseSignOptions: List<Storage.SignUrlOption>

  init {
    val options = StorageOptions.newBuilder().setProjectId(spec.projectId)
    val signOptionsList = mutableListOf(
      Storage.SignUrlOption.withV4Signature(),
      Storage.SignUrlOption.withPathStyle()
    )

    if (spec.endpoint != GOOGLE_CLOUD_STORAGE_URL) {
      options
        .setHost(spec.endpoint)
        .setCredentials(NoCredentials.getInstance())

      signOptionsList.addAll(
        listOf(
          Storage.SignUrlOption.withHostName(spec.endpoint),
          Storage.SignUrlOption.signWith(emulatorSigner)
        )
      )
    }

    baseSignOptions = signOptionsList.toList()
    storage = options.build().service
  }

  override suspend fun read(ref: ArtifactReference): InputStream {
    val blobName = resolveAbsolute(ref.path)
    val blobId = BlobId.of(spec.bucketName, blobName)
    try {
      return withContext(Dispatchers.IO) {
        val blob = storage.get(blobId)
          ?: throw NoSuchElementException("Artifact not found: gs://${spec.bucketName}/$blobName")
        GcsArtifactInputStream(Channels.newInputStream(blob.reader()))
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: StorageException) {
      throw GcsStorageException(
        e.code,
        "GCS error (code=${e.code}, reason=${e.reason}): gs://${spec.bucketName}/$blobName",
        e
      )
    } catch (e: NoSuchElementException) {
      throw e
    } catch (e: Exception) {
      throw GcsStorageException(null, "Failed to read from GCS: gs://${spec.bucketName}/$blobName", e)
    }
  }

  override suspend fun write(path: String, content: InputStream) = try {
    val blobName = resolveAbsolute(path)
    val blobId = BlobId.of(spec.bucketName, blobName)
    val blobInfo = BlobInfo.newBuilder(blobId).build()
    withContext(Dispatchers.IO) {
      val writer = storage.writer(blobInfo)
      Channels.newOutputStream(writer).use { output ->
        content.copyTo(output)
      }
    }
    ArtifactReference(path = path, checksum = "")
  } catch (e: CancellationException) {
    throw e
  } catch (e: IllegalArgumentException) {
    // resolveAbsolute rejects unsafe paths from inside this try; that verdict is permanent
    throw e
  } catch (e: StorageException) {
    throw GcsStorageException(
      e.code,
      "GCS error (code=${e.code}, reason=${e.reason}): gs://${spec.bucketName}/$path",
      e
    )
  } catch (e: Exception) {
    throw GcsStorageException(null, "Failed to write artifact to GCS ($spec): $path", e)
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ArtifactReference(
    path = makeSignUrl(ref.path, HttpMethod.GET, duration),
    checksum = ref.checksum
  )

  override suspend fun writeAccess(path: String, duration: Duration) = makeSignUrl(path, HttpMethod.PUT, duration)

  private suspend fun makeSignUrl(path: String, method: HttpMethod, duration: Duration): String {
    val blobName = resolveAbsolute(path)
    val blobInfo = BlobInfo.newBuilder(BlobId.of(spec.bucketName, blobName)).build()
    val signOptions = baseSignOptions + Storage.SignUrlOption.httpMethod(method)
    val url = withContext(Dispatchers.IO) {
      storage.signUrl(blobInfo, duration.toMinutes(), TimeUnit.MINUTES, *signOptions.toTypedArray())
    }
    val uri = URI(url.toString())
    return uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
  }

  private fun resolveAbsolute(path: String): String {
    // GCS takes ".." as a literal name component, so containment has to be checked here.
    ArtifactPaths.requireSafePath(path)
    val prefix = spec.prefix
    return if (prefix.isEmpty()) path else "$prefix/$path"
  }

  override fun close() {
    try {
      storage.close()
    } catch (e: Exception) {
      log.warn("Failed to close GCS storage client", e)
    }
  }
}

internal class GcsArtifactInputStream(source: InputStream) : FilterInputStream(source) {
  private inline fun <T> readRemote(block: () -> T): T = try {
    block()
  } catch (error: StorageException) {
    throw GcsStorageException(error.code, "Artifact response stream failed.", error)
  } catch (error: IOException) {
    throw GcsStorageException(null, "Artifact response stream failed.", error)
  }

  override fun read(): Int = readRemote { `in`.read() }
  override fun read(buffer: ByteArray, offset: Int, length: Int): Int = readRemote { `in`.read(buffer, offset, length) }
  override fun close() = readRemote { `in`.close() }
}
