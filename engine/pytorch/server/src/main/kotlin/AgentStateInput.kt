package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.api.server.MAX_AGENT_STATE_BYTES
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun prepareAgentState(
  source: Path,
  target: Path,
  maxFileBytes: Long = MAX_AGENT_STATE_BYTES,
  maxUnpackedBytes: Long = MAX_AGENT_STATE_BYTES,
) {
  require(maxFileBytes > 0 && maxUnpackedBytes > 0) { "State byte limits must be positive" }
  require(Files.size(source) <= maxFileBytes) { "Agent state at '$source' exceeds received-byte limit: $maxFileBytes" }
  try {
    Files.newInputStream(source).buffered().use { input ->
      input.mark(8)
      val header = input.readNBytes(8)
      input.reset()
      val magic = header.take(4).toByteArray().toString(Charsets.ISO_8859_1)
      Files.newOutputStream(target).buffered().use { output ->
        when (magic) {
          "PK\u0003\u0004" -> copyStateArchive(source, output, maxUnpackedBytes)
          "IFED" -> {
            require(header.size == 8) { "Truncated IFED state at '$source'" }
            output.write(input.readNBytes(8))
            val payload = Files.createTempFile(target.toAbsolutePath().parent, "state-payload-", ".zip")
            try {
              // ZIP64 offsets in agent payloads are relative to the bytes after the IFED header.
              Files.newOutputStream(payload).buffered().use { copyStateBytes(input, it, maxFileBytes - 8, source) }
              copyStateArchive(payload, output, maxUnpackedBytes, source)
            } finally {
              Files.deleteIfExists(payload)
            }
          }
          "CPKL" -> copyStateBytes(input, output, minOf(maxFileBytes, maxUnpackedBytes), source)
          else -> throw IllegalArgumentException("Unrecognized agent state format at '$source'")
        }
      }
    }
  } catch (error: Exception) {
    Files.deleteIfExists(target)
    throw error
  }
}

private fun copyStateArchive(archivePath: Path, output: OutputStream, limit: Long, source: Path = archivePath) {
  ZipFile(archivePath.toFile()).use { archive ->
    ZipOutputStream(output).use { checked ->
      // PyTorch reads only the bounded, regenerated archive, never the supplied ZIP metadata.
      checked.setLevel(0)
      var remaining = limit
      require(archive.size() > 0) { "Empty state archive at '$source'" }
      for (entry in archive.entries()) {
        checked.putNextEntry(ZipEntry(entry.name))
        archive.getInputStream(entry).use { input ->
          remaining -= copyStateBytes(input, checked, remaining, source)
        }
        checked.closeEntry()
      }
    }
  }
}

private fun copyStateBytes(input: InputStream, output: OutputStream, limit: Long, source: Path): Long {
  val buffer = ByteArray(65536)
  var count = 0L
  while (true) {
    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - count + 1).toInt())
    if (read < 0) return count
    count += read
    require(count <= limit) { "Agent state at '$source' exceeds unpacked-byte limit" }
    output.write(buffer, 0, read)
  }
}
