package org.jetbrains.ifed.engine.pytorch.server

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AgentStateInputTest {
  @TempDir lateinit var tmp: Path

  private fun archive(vararg contents: ByteArray, prefix: ByteArray = byteArrayOf()): Path {
    val path = tmp.resolve("input.state")
    Files.newOutputStream(path).use { output ->
      output.write(prefix)
      ZipOutputStream(output).use { zip ->
        contents.forEachIndexed { index, bytes ->
          zip.putNextEntry(ZipEntry("archive/$index"))
          zip.write(bytes)
          zip.closeEntry()
        }
      }
    }
    return path
  }

  @Test
  fun receivedLimitRejectsBeforeCreatingOutput() {
    val source = archive(ByteArray(100))
    val target = tmp.resolve("output.state")
    val error = assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, target, maxFileBytes = Files.size(source) - 1)
    }
    assertTrue(error.message!!.contains("received-byte"))
    assertFalse(Files.exists(target))
  }

  @Test
  fun compressedExpansionStopsAtLimitAndRemovesPartialOutput() {
    val source = archive(ByteArray(100_000))
    assertTrue(Files.size(source) < 1024)
    val target = tmp.resolve("output.state")
    val error = assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, target, maxUnpackedBytes = 1024)
    }
    assertTrue(error.message!!.contains("unpacked-byte"))
    assertFalse(Files.exists(target))
  }

  @Test
  fun unpackedLimitIsSharedByAllEntries() {
    val source = archive(ByteArray(600), ByteArray(600))
    assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, tmp.resolve("output.state"), maxUnpackedBytes = 1000)
    }
  }

  @Test
  fun exactLimitsAllowArchiveAndPreserveEveryEntry() {
    val contents = arrayOf(ByteArray(500) { it.toByte() }, "hello".toByteArray())
    val source = archive(*contents)
    val target = tmp.resolve("output.state")
    prepareAgentState(source, target, maxFileBytes = Files.size(source), maxUnpackedBytes = 505)
    ZipFile(target.toFile()).use { zip ->
      contents.forEachIndexed { index, expected ->
        assertContentEquals(expected, zip.getInputStream(zip.getEntry("archive/$index")).readBytes())
      }
    }
  }

  @Test
  fun ifedArchivePreservesHeaderAndChecksExpansion() {
    val header = byteArrayOf(73, 70, 69, 68, 1, 0, 0, 0)
    val source = archive(ByteArray(100), prefix = header)
    val target = tmp.resolve("output.state")
    prepareAgentState(source, target, maxUnpackedBytes = 100)
    assertContentEquals(header, Files.newInputStream(target).use { it.readNBytes(8) })
    ZipFile(target.toFile()).use { zip ->
      assertContentEquals(ByteArray(100), zip.getInputStream(zip.getEntry("archive/0")).readBytes())
    }
    assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, target, maxUnpackedBytes = 99)
    }
    assertFalse(Files.exists(target))
  }

  @Test
  fun forgedUnpackedSizeCannotBypassStreamingLimit() {
    val source = archive(ByteArray(100_000))
    val bytes = Files.readAllBytes(source)
    val central = bytes.indices.first { i ->
      i + 4 <= bytes.size && bytes.copyOfRange(i, i + 4).contentEquals(byteArrayOf(80, 75, 1, 2))
    }
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(central + 24, 1)
    Files.write(source, bytes)
    val error = assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, tmp.resolve("output.state"), maxUnpackedBytes = 1000)
    }
    assertTrue(error.message!!.contains("unpacked-byte"))
  }

  @Test
  fun plainPickleIsCopiedWithBothByteLimits() {
    val bytes = "CPKL\u0000\u0000\u0000\u0000payload".toByteArray()
    val source = Files.write(tmp.resolve("input.state"), bytes)
    val target = tmp.resolve("output.state")
    prepareAgentState(source, target, maxFileBytes = bytes.size.toLong(), maxUnpackedBytes = bytes.size.toLong())
    assertContentEquals(bytes, Files.readAllBytes(target))
    assertFailsWith<IllegalArgumentException> {
      prepareAgentState(source, target, maxUnpackedBytes = bytes.size.toLong() - 1)
    }
    assertFalse(Files.exists(target))
  }

  @Test
  fun invalidArchiveNeverProducesAnOutput() {
    val source = Files.write(tmp.resolve("input.state"), "IFED\u0001\u0000\u0000\u0000bad".toByteArray())
    val target = tmp.resolve("output.state")
    assertFailsWith<java.util.zip.ZipException> { prepareAgentState(source, target) }
    assertFalse(Files.exists(target))
  }
}
