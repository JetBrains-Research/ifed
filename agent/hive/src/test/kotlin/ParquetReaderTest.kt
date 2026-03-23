package org.jetbrains.ifed.agent.hive

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ParquetReaderTest {

  @Test
  fun `read parquet with int32 column returns Int values`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("ints.parquet")
    writeParquet(file) {
      intField("label")
      row("label" to 10)
      row("label" to 20)
      row("label" to 30)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(3, records.size)
    assertEquals(10, records[0]["label"])
    assertEquals(20, records[1]["label"])
    assertEquals(30, records[2]["label"])
  }

  @Test
  fun `read parquet with float column converts Float to Double`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("floats.parquet")
    writeParquet(file) {
      floatField("score")
      row("score" to 1.0f)
      row("score" to 0.5f)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(2, records.size)
    assertEquals(1.0, records[0]["score"] as Double, 1e-6)
    assertEquals(0.5, records[1]["score"] as Double, 1e-6)
  }

  @Test
  fun `read parquet with double column returns Double values`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("doubles.parquet")
    writeParquet(file) {
      doubleField("value")
      row("value" to 3.14)
      row("value" to -2.71)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(2, records.size)
    assertEquals(3.14, records[0]["value"] as Double, 1e-9)
    assertEquals(-2.71, records[1]["value"] as Double, 1e-9)
  }

  @Test
  fun `read parquet with long column returns Long values`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("longs.parquet")
    writeParquet(file) {
      longField("id")
      row("id" to 100L)
      row("id" to 9_999_999_999L)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(2, records.size)
    assertEquals(100L, records[0]["id"])
    assertEquals(9_999_999_999L, records[1]["id"])
  }

  @Test
  fun `read parquet with int and float columns returns correct values per row`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("mixed.parquet")
    writeParquet(file) {
      intField("label")
      floatField("score")
      row("label" to 0, "score" to 0.1f)
      row("label" to 1, "score" to 0.9f)
      row("label" to 2, "score" to 0.5f)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(3, records.size)
    assertEquals(0, records[0]["label"])
    assertEquals(0.1, records[0]["score"] as Double, 1e-6)
    assertEquals(1, records[1]["label"])
    assertEquals(0.9, records[1]["score"] as Double, 1e-6)
    assertEquals(2, records[2]["label"])
    assertEquals(0.5, records[2]["score"] as Double, 1e-6)
  }

  @Test
  fun `read parquet with string column returns String values`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("strings.parquet")
    writeParquet(file) {
      stringField("name")
      row("name" to "alice")
      row("name" to "bob")
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(2, records.size)
    assertEquals("alice", records[0]["name"])
    assertEquals("bob", records[1]["name"])
  }

  @Test
  fun `read parquet with empty string value returns empty string`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("emptystr.parquet")
    writeParquet(file) {
      stringField("tag")
      row("tag" to "")
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(1, records.size)
    assertEquals("", records[0]["tag"])
  }

  @Test
  fun `read parquet with byte array column returns unsigned int values`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("bytes.parquet")
    val pixelBytes = byteArrayOf(0, 127.toByte(), 255.toByte())

    writeParquet(file) {
      bytesField("pixels")
      row("pixels" to java.nio.ByteBuffer.wrap(pixelBytes))
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(1, records.size)
    @Suppress("UNCHECKED_CAST")
    val ints = records[0]["pixels"] as List<Int>
    assertEquals(3, ints.size)
    assertEquals(0, ints[0])
    assertEquals(127, ints[1])
    assertEquals(255, ints[2])
  }

  @Test
  fun `read parquet with single zero byte returns 0`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("zerobyte.parquet")
    writeParquet(file) {
      bytesField("data")
      row("data" to java.nio.ByteBuffer.wrap(byteArrayOf(0)))
    }

    val records = ParquetReader.readAsRecords(file)

    @Suppress("UNCHECKED_CAST")
    val ints = records[0]["data"] as List<Int>
    assertEquals(listOf(0), ints)
  }

  @Test
  fun `read parquet with max byte value returns 255`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("maxbyte.parquet")
    writeParquet(file) {
      bytesField("data")
      row("data" to java.nio.ByteBuffer.wrap(byteArrayOf(255.toByte())))
    }

    val records = ParquetReader.readAsRecords(file)

    @Suppress("UNCHECKED_CAST")
    val ints = records[0]["data"] as List<Int>
    assertEquals(listOf(255), ints)
  }

  @Test
  fun `read parquet with high byte value treats it as unsigned`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("highbyte.parquet")
    writeParquet(file) {
      bytesField("data")
      row("data" to java.nio.ByteBuffer.wrap(byteArrayOf(128.toByte())))
    }

    val records = ParquetReader.readAsRecords(file)

    @Suppress("UNCHECKED_CAST")
    val ints = records[0]["data"] as List<Int>
    assertEquals(listOf(128), ints)
  }

  @Test
  fun `read empty parquet file returns empty list`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("empty.parquet")
    writeParquet(file) {
      intField("x")
    }

    val records = ParquetReader.readAsRecords(file)

    assertTrue(records.isEmpty())
  }

  @Test
  fun `each record contains only the fields defined in the schema`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("fields.parquet")
    writeParquet(file) {
      intField("a")
      intField("b")
      row("a" to 1, "b" to 2)
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(1, records.size)
    assertEquals(setOf("a", "b"), records[0].keys)
  }

  @Test
  fun `reads large number of rows correctly`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("large.parquet")
    val count = 1000
    writeParquet(file) {
      intField("idx")
      repeat(count) { i -> row("idx" to i) }
    }

    val records = ParquetReader.readAsRecords(file)

    assertEquals(count, records.size)
    records.forEachIndexed { i, record ->
      assertEquals(i, record["idx"])
    }
  }

  @Test
  fun `readAsRecords returns equal results on repeated calls`(@TempDir tempDir: Path) {
    val file = tempDir.resolve("twocalls.parquet")
    writeParquet(file) {
      intField("v")
      row("v" to 42)
    }

    val first = ParquetReader.readAsRecords(file)
    val second = ParquetReader.readAsRecords(file)

    assertEquals(first, second)
  }
}
