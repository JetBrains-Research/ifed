package org.jetbrains.ifed.engine.pytorch.common

import java.io.FileOutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class TempStateDir(val path: String) : AutoCloseable {
  override fun close() {
    Path.of(path).toFile().deleteRecursively()
  }

  override fun toString() = path
}

object StateZip {
  fun tmpDir(): TempStateDir {
    val dir = Files.createTempDirectory("pytorch_state").toRealPath().toString()
    return TempStateDir(dir)
  }

  fun zipState(stateDir: String, statePath: String) {
    val dir = Path.of(stateDir)
    val target = Path.of(statePath)
    target.parent?.let { Files.createDirectories(it) }
    ZipOutputStream(FileOutputStream(target.toFile())).use { zos ->
      Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          val entryName = dir.relativize(file).toString()
          zos.putNextEntry(ZipEntry(entryName))
          Files.copy(file, zos)
          zos.closeEntry()
          return FileVisitResult.CONTINUE
        }
      })
    }
  }

  fun unzipStateTo(statePath: String, targetDir: String): String {
    return unzipStateToDir(statePath, Path.of(targetDir))
  }

  fun unzipState(statePath: String): TempStateDir {
    val targetDir = Files.createTempDirectory("pytorch_state").toRealPath()
    unzipStateToDir(statePath, targetDir)
    return TempStateDir(targetDir.toString())
  }

  private fun unzipStateToDir(statePath: String, targetDir: Path): String {
    val source = Path.of(statePath)
    Files.createDirectories(targetDir)
    ZipFile(source.toFile()).use { zip ->
      for (entry in zip.entries()) {
        if (entry.isDirectory) continue
        val target = targetDir.resolve(entry.name).normalize()
        require(target.startsWith(targetDir)) { "Zip entry outside target dir: ${entry.name}" }
        target.parent?.let { Files.createDirectories(it) }
        zip.getInputStream(entry).use { input ->
          Files.copy(input, target)
        }
      }
    }
    return targetDir.toString()
  }
}
