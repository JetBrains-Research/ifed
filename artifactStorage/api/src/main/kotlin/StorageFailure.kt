package org.jetbrains.ifed.artifactStorage.api

import org.jetbrains.ifed.common.std.RetryableFailure
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream

interface RemoteStorageFailure {
  val statusCode: Int?
}

class StorageRetriesExhaustedException(cause: Exception) :
  IOException("Artifact transfer retry budget exhausted.", cause), RetryableFailure {
  override val transient = true
}

class LocalArtifactIOException(cause: IOException) : IOException("Local artifact file I/O failed.", cause)

inline fun <T> localArtifactIO(block: () -> T): T = try {
  block()
} catch (error: IOException) {
  throw LocalArtifactIOException(error)
}

internal class LocalArtifactOutputStream(private val delegate: OutputStream) : OutputStream() {
  override fun write(value: Int) = localArtifactIO { delegate.write(value) }
  override fun write(buffer: ByteArray, offset: Int, length: Int) = localArtifactIO { delegate.write(buffer, offset, length) }
  override fun flush() = localArtifactIO { delegate.flush() }
  override fun close() = localArtifactIO { delegate.close() }
}

internal class LocalArtifactInputStream(source: InputStream) : FilterInputStream(source) {
  override fun read(): Int = localArtifactIO { `in`.read() }
  override fun read(buffer: ByteArray, offset: Int, length: Int): Int = localArtifactIO { `in`.read(buffer, offset, length) }
  override fun close() = localArtifactIO { `in`.close() }
}
