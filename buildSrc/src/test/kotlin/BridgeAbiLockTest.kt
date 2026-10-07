package buildsrc.convention

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BridgeAbiLockTest {
  @TempDir
  lateinit var directory: File

  @Test
  fun `a changed hash requires a different ABI version and leaves the lock intact`() {
    val lock = directory.resolve("bridge-abi.lock").apply { writeText("# ABI lock\n3.0.2 oldhash\n") }
    val original = lock.readText()

    val error = assertThrows(IllegalArgumentException::class.java) { BridgeAbiLock.update(lock, "3.0.2", "newhash") }

    assertTrue(error.message!!.contains("Bump project.version"))
    assertEquals(original, lock.readText())
  }

  @Test
  fun `a bumped ABI version records the new hash and preserves the header`() {
    val lock = directory.resolve("bridge-abi.lock").apply { writeText("# ABI lock\n\n3.0.2 oldhash\n") }

    BridgeAbiLock.update(lock, "3.0.3", "newhash")

    assertEquals("# ABI lock\n\n3.0.3 newhash\n", lock.readText())
  }

  @Test
  fun `an unchanged version and hash update is idempotent`() {
    val lock = directory.resolve("bridge-abi.lock").apply { writeText("3.0.2 oldhash\n") }

    BridgeAbiLock.update(lock, "3.0.2", "oldhash")

    assertEquals("3.0.2 oldhash\n", lock.readText())
  }

  @Test
  fun `a malformed lock cannot be overwritten`() {
    val lock = directory.resolve("bridge-abi.lock").apply { writeText("3.0.2\n") }

    assertThrows(IllegalArgumentException::class.java) { BridgeAbiLock.update(lock, "3.0.3", "newhash") }

    assertEquals("3.0.2\n", lock.readText())
  }
}
