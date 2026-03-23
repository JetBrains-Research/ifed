package org.jetbrains.ifed.common.std

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

object Zip {
  fun extract(source: Path, targetDir: Path) {
    ZipFile(source.toFile()).use { zip ->
      val normalizedTargetDir = targetDir.normalize()
      for (entry in zip.entries()) {
        val resolved = targetDir.resolve(entry.name).normalize()
        require(resolved.startsWith(normalizedTargetDir)) {
          "Zip entry escapes target directory: ${entry.name}"
        }
        if (entry.isDirectory) {
          resolved.createDirectories()
        } else {
          resolved.parent.createDirectories()
          zip.getInputStream(entry).use { input ->
            resolved.writeBytes(input.readBytes())
          }
        }
      }
    }
  }

  fun isZip(path: Path): Boolean {
    return try {
      val bytes = ByteArray(4)
      Files.newInputStream(path).use { it.read(bytes) }
      bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
        bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
    } catch (_: Exception) {
      false
    }
  }

  fun create(dest: Path, block: ZipBuilder.() -> Unit) {
    ZipOutputStream(Files.newOutputStream(dest)).use { zos ->
      ZipBuilder(zos).block()
    }
  }

  class ZipBuilder(private val zos: ZipOutputStream) {
    fun entry(name: String, content: ByteArray) {
      zos.putNextEntry(ZipEntry(name))
      zos.write(content)
      zos.closeEntry()
    }

    fun entry(name: String, source: Path) {
      zos.putNextEntry(ZipEntry(name))
      Files.newInputStream(source).use { it.copyTo(zos) }
      zos.closeEntry()
    }

    fun entry(name: String, source: InputStream) {
      zos.putNextEntry(ZipEntry(name))
      source.copyTo(zos)
      zos.closeEntry()
    }
  }
}
