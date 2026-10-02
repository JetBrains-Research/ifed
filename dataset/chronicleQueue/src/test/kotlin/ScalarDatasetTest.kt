package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.*
import org.jetbrains.ifed.dataset.common.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class ScalarDatasetTest {
  enum class Status { NEW, ACTIVE }
  @Dataset("Scalars")
  data class Scalars(val byte: Byte, val short: Short, val ubyte: UByte, val ushort: UShort,
                     val uint: UInt, val char: Char, val status: Status?, val nullable: Int?)
  @Dataset("Unsupported") data class UnsignedLong(val value: ULong?)
  @Dataset("Unsupported") data class Container(val value: List<Int>)
  @Dataset("Unsupported") data class ArrayField(val value: IntArray)
  @Dataset("Unsupported") data class ObjectField(val value: Any)

  @Test
  fun `scalar widths code units and enum identity survive reopening`(@TempDir dir: Path) = runTest {
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      TypedDatasetWriterImpl(Scalars::class, storage, RetentionPolicy()).use { writer ->
        for (ch in listOf('\u0000', '\uD800', '\uDC00', '\uFFFF')) {
          writer.write(Scalars(Byte.MIN_VALUE, Short.MIN_VALUE, UByte.MAX_VALUE, UShort.MAX_VALUE,
            UInt.MAX_VALUE, ch, Status.ACTIVE, null))
        }
        writer.write(Scalars(0, 0, 0u, 0u, 0u, 'A', null, 0))
      }
    }
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      val metadata = storage.list().single()
      assertEquals("kotlin.UInt", metadata.fields["uint"])
      assertEquals("categorical", metadata.fields["status"])
      val records = storage.openToRead(metadata.id).use { it.iterate().toList() }
      assertEquals(5, records.size)
      val fields = records.first().fields
      assertEquals(Byte.MIN_VALUE, fields["byte"])
      assertEquals(Short.MIN_VALUE, fields["short"])
      assertEquals(UByte.MAX_VALUE, fields["ubyte"])
      assertEquals(UShort.MAX_VALUE, fields["ushort"])
      assertEquals(UInt.MAX_VALUE, fields["uint"])
      assertEquals(DatasetEnumValue("ACTIVE", 1), fields["status"])
      assertNull(fields["nullable"])
      assertEquals(listOf('\u0000', '\uD800', '\uDC00', '\uFFFF'), records.take(4).map { it.fields["char"] })
      assertNull(records.last().fields["status"])
      assertEquals(0, records.last().fields["nullable"])
    }
  }

  @Test
  fun `unsupported declarations fail before any dataset is created`(@TempDir dir: Path) {
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      for (type in listOf(UnsignedLong::class, Container::class, ArrayField::class, ObjectField::class)) {
        val error = assertFailsWith<IllegalArgumentException> { TypedDatasetWriterImpl(type, storage, RetentionPolicy()) }
        assertTrue(error.message!!.contains("field 'value' has unsupported type"))
        assertTrue(storage.list().isEmpty())
        assertTrue(dir.toFile().listFiles().orEmpty().isEmpty())
      }
      for (type in listOf("uint64", "kotlin.ULong", "kotlin.collections.List")) {
        assertFailsWith<IllegalArgumentException> { DeclaredDatasetWriterImpl("Unsupported", mapOf("value" to type), storage, RetentionPolicy()) }
        assertTrue(storage.list().isEmpty())
        assertTrue(dir.toFile().listFiles().orEmpty().isEmpty())
      }
    }
  }

  @Test
  fun `declared unsigned values preserve width and reject overflow`(@TempDir dir: Path) = runTest {
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(dir)).use { storage ->
      DeclaredDatasetWriterImpl("Scalars", mapOf("small" to "uint16", "wide" to "uint32"), storage, RetentionPolicy()).use {
        it.write(mapOf("small" to 65535, "wide" to 4294967295L))
        it.write(mapOf("small" to 65536, "wide" to 4294967296L))
      }
      val rows = storage.openToRead(storage.list().single().id).use { it.iterate().toList() }
      assertEquals(UShort.MAX_VALUE, rows[0].fields["small"])
      assertEquals(UInt.MAX_VALUE, rows[0].fields["wide"])
      assertNull(rows[1].fields["small"])
      assertNull(rows[1].fields["wide"])
    }
  }
}
