package org.jetbrains.ifed.common.std

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Recursively deletes [path] without following symlinks — a symlinked dir is removed as a link, never descended into (unlike File.deleteRecursively). No-op if absent. */
fun deleteRecursivelyNoFollow(path: Path) {
  if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
  Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
      Files.deleteIfExists(file)
      return FileVisitResult.CONTINUE
    }

    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
      Files.deleteIfExists(dir)
      return FileVisitResult.CONTINUE
    }
  })
}
