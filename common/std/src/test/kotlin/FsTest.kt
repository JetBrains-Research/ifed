package org.jetbrains.ifed.common.std

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FsTest {
  @Test
  fun `does not follow a symlinked directory into external source`(@TempDir tmp: Path) {
    val source = tmp.resolve("source").createDirectories()
    val keep = source.resolve("__init__.py").also { it.writeText("x = 1") }

    val build = tmp.resolve("build").createDirectories()
    Files.createSymbolicLink(build.resolve("linked"), source)

    deleteRecursivelyNoFollow(build)

    assertFalse(build.exists(), "build dir is deleted")
    assertTrue(source.exists(), "symlink target dir survives")
    assertTrue(keep.exists(), "file inside the symlink target is not deleted")
  }

  @Test
  fun `does not delete a symlinked file's target`(@TempDir tmp: Path) {
    val target = tmp.resolve("target.txt").also { it.writeText("keep") }
    val build = tmp.resolve("build").createDirectories()
    Files.createSymbolicLink(build.resolve("link.txt"), target)

    deleteRecursivelyNoFollow(build)

    assertFalse(build.exists())
    assertTrue(target.exists(), "symlink target file survives")
  }

  @Test
  fun `deletes nested regular files and directories`(@TempDir tmp: Path) {
    val root = tmp.resolve("root").createDirectories()
    root.resolve("a.txt").writeText("a")
    root.resolve("sub").createDirectories().resolve("b.txt").writeText("b")

    deleteRecursivelyNoFollow(root)

    assertFalse(root.exists())
  }

  @Test
  fun `is a no-op when the path is absent`(@TempDir tmp: Path) {
    deleteRecursivelyNoFollow(tmp.resolve("missing"))
  }
}
