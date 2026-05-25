package org.jetbrains.ifed.common.std

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile

object TarGz {
  fun extract(tarball: Path, targetDir: Path) {
    TarArchiveInputStream(
      GzipCompressorInputStream(BufferedInputStream(Files.newInputStream(tarball)))
    ).use { tar ->
      var entry = tar.nextEntry
      while (entry != null) {
        val target = targetDir.resolve(entry.name).normalize()
        require(target.startsWith(targetDir)) { "Entry escapes target directory: ${entry.name}" }
        require(!entry.isSymbolicLink) { "Symlinks not allowed: ${entry.name}" }
        if (entry.isDirectory) {
          target.createDirectories()
        } else {
          target.parent.createDirectories()
          Files.newOutputStream(target).use { out -> tar.copyTo(out) }
        }
        entry = tar.nextEntry
      }
    }
  }

  fun create(dest: Path, entries: Map<String, ByteArray>) {
    TarArchiveOutputStream(
      GzipCompressorOutputStream(BufferedOutputStream(Files.newOutputStream(dest)))
    ).use { tar ->
      for ((name, content) in entries) {
        val entry = TarArchiveEntry(name)
        entry.size = content.size.toLong()
        tar.putArchiveEntry(entry)
        tar.write(content)
        tar.closeArchiveEntry()
      }
    }
  }

  fun createFromDirectory(sourceDir: Path, dest: Path) {
    TarArchiveOutputStream(
      GzipCompressorOutputStream(BufferedOutputStream(Files.newOutputStream(dest)))
    ).use { tar ->
      Files.walk(sourceDir).use { paths ->
        paths.filter { it.isRegularFile() }.forEach { path ->
          val name = sourceDir.relativize(path).joinToString("/")
          val entry = TarArchiveEntry(name)
          entry.size = Files.size(path)
          if (Files.isExecutable(path)) entry.mode = 493
          tar.putArchiveEntry(entry)
          Files.newInputStream(path).use { input -> input.copyTo(tar) }
          tar.closeArchiveEntry()
        }
      }
    }
  }
}
