package org.jetbrains.ifed.engine.pytorch.common

import org.jetbrains.ifed.engine.api.common.*
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatasetMaterializerTest {

  @Test
  fun `field shape failure reports expected and actual dimensions`(@TempDir dir: Path) = runTest {
    val error = assertFailsWith<DatasetFieldFailure> {
      DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("features" to floatArrayOf(1f, 2f)))),
        mapOf("features" to FieldDescriptor(DataType.FLOAT32, 4, shape = listOf(2, 2))), dir.resolve("out.safetensors"))
    }
    val field = error.context.fields.single()
    assertEquals("features", field.field.name)
    assertEquals(TensorDescription(DiagnosticType.FLOAT32, listOf(2, 2)), field.expected)
    assertEquals(TensorDescription(DiagnosticType.FLOAT32, listOf(2)), field.actual)
    assertEquals(ExecutionStage.DATASET_MATERIALIZATION, error.stage)
  }

  @Test
  fun `materialize writes safetensors format`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(
      DatasetRecord(mapOf("x" to 1.0f)),
      DatasetRecord(mapOf("x" to 2.5f)),
      DatasetRecord(mapOf("x" to -3.14f)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    val x = headers.first()
    assertEquals("x", x.name)
    assertEquals("F32", x.dtype)
    assertEquals(listOf(3), x.shape)

    val stats = SafetensorsInspector.readStats(outputPath).associateBy { it.name }
    assertEquals(-3.14, stats["x"]!!.min!!, 0.01)
    assertEquals(2.5, stats["x"]!!.max!!, 1e-6)
  }

  @Test
  fun `materialize writes multiple fields sorted by name`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "b" to FieldDescriptor(DataType.INT32),
      "a" to FieldDescriptor(DataType.FLOAT64),
    )
    val records = listOf(
      DatasetRecord(mapOf("b" to 10, "a" to 1.1)),
      DatasetRecord(mapOf("b" to 20, "a" to 2.2)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("F64", headers["a"]!!.dtype)
    assertEquals(listOf(2), headers["a"]!!.shape)
    assertEquals("I32", headers["b"]!!.dtype)
    assertEquals(listOf(2), headers["b"]!!.shape)

    val stats = SafetensorsInspector.readStats(outputPath).associateBy { it.name }
    assertEquals(1.1, stats["a"]!!.min!!, 1e-9)
    assertEquals(2.2, stats["a"]!!.max!!, 1e-9)
    assertEquals(10.0, stats["b"]!!.min!!, 1e-9)
    assertEquals(20.0, stats["b"]!!.max!!, 1e-9)
  }

  @Test
  fun `materialize handles vector fields with 2D shape`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("features" to FieldDescriptor(DataType.FLOAT32, elementsPerRecord = 3))
    val records = listOf(
      DatasetRecord(mapOf("features" to listOf(1.0f, 2.0f, 3.0f))),
      DatasetRecord(mapOf("features" to listOf(4.0f, 5.0f, 6.0f))),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    assertEquals("F32", headers[0].dtype)
    assertEquals(listOf(2, 3), headers[0].shape)

    val stats = SafetensorsInspector.readStats(outputPath).first()
    assertEquals(6, stats.numElements)
    assertEquals(1.0, stats.min!!, 1e-6)
    assertEquals(6.0, stats.max!!, 1e-6)
  }

  @Test
  fun `materialize writes empty dataset`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    assertEquals(listOf(0), headers[0].shape)
    assertEquals(0, SafetensorsInspector.readStats(outputPath).first().numElements)
  }

  @Test
  fun `materialize returns record count`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = (1..5).map { DatasetRecord(mapOf("x" to it.toFloat())) }

    val count = DatasetMaterializer.materialize(records, schema, outputPath)
    assertEquals(5L, count)
  }

  @Test
  fun `a field missing from every record becomes an all-null column`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32), "y" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(DatasetRecord(mapOf("x" to 1.0f)))

    DatasetMaterializer.materialize(records, schema, outputPath)

    assertEquals("y", SafetensorsInspector.readMetadata(outputPath)["null_columns"])
    val mask = SafetensorsInspector.readHeader(outputPath).first { it.name == "y.__null__" }
    assertEquals(listOf<Byte>(1), readBytes(outputPath, mask.dataStart, mask.dataEnd).toList())
    assertEquals(listOf(0.0f), readFloats(outputPath, "y").toList())
  }

  @Test
  fun `materialize throws on non-numeric value`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(DatasetRecord(mapOf("x" to "not-a-number")))

    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(records, schema, outputPath)
    }
    assertEquals(FailureReason.DATASET_FIELD_INVALID, (ex as DatasetFieldFailure).reason)
    val field = ex.context.fields.single()
    assertEquals("x", field.field.name)
    assertEquals(TensorDescription(DiagnosticType.FLOAT32, emptyList()), field.expected)
    assertEquals(TensorDescription(DiagnosticType.STRING, emptyList()), field.actual)
    assertFalse(ex.message.orEmpty().contains("not-a-number"))
  }

  @Test
  fun `materialize throws on empty schema`(@TempDir tempDir: Path) = runTest {
    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(emptyList(), emptyMap(), tempDir.resolve("out.safetensors"))
    }
    assertTrue(ex.message.orEmpty().contains("schema"))
  }

  @Test
  fun `materialize throws on int32 overflow`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("id" to FieldDescriptor(DataType.INT32))
    val records = listOf(DatasetRecord(mapOf("id" to 3000000000L)))

    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(records, schema, outputPath)
    }
    assertEquals(FailureReason.DATASET_FIELD_INVALID, (ex as DatasetFieldFailure).reason)
  }

  @Test
  fun `materialize creates parent directories`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("deeply").resolve("nested").resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)
    assertTrue(Files.exists(outputPath))
  }

  @Test
  fun `materialize writes int8 int16 uint8 columns`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "i8" to FieldDescriptor(DataType.INT8),
      "i16" to FieldDescriptor(DataType.INT16),
      "u8" to FieldDescriptor(DataType.UINT8),
    )
    val records = listOf(
      DatasetRecord(mapOf("i8" to -128, "i16" to -32768, "u8" to 0)),
      DatasetRecord(mapOf("i8" to 0, "i16" to 100, "u8" to 128)),
      DatasetRecord(mapOf("i8" to 127, "i16" to 32767, "u8" to 255)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("I8", headers["i8"]!!.dtype)
    assertEquals(listOf(3), headers["i8"]!!.shape)
    assertEquals("I16", headers["i16"]!!.dtype)
    assertEquals("U8", headers["u8"]!!.dtype)

    val stats = SafetensorsInspector.readStats(outputPath).associateBy { it.name }
    assertEquals(-128.0, stats["i8"]!!.min!!, 1e-9)
    assertEquals(127.0, stats["i8"]!!.max!!, 1e-9)
    assertEquals(-32768.0, stats["i16"]!!.min!!, 1e-9)
    assertEquals(32767.0, stats["i16"]!!.max!!, 1e-9)
    assertEquals(0.0, stats["u8"]!!.min!!, 1e-9)
    assertEquals(255.0, stats["u8"]!!.max!!, 1e-9)
  }

  @Test
  fun `materialize writes vector columns for new dtypes`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "i8v" to FieldDescriptor(DataType.INT8, elementsPerRecord = 3),
      "f16v" to FieldDescriptor(DataType.FLOAT16, elementsPerRecord = 2),
      "boolv" to FieldDescriptor(DataType.BOOL, elementsPerRecord = 2),
    )
    val records = listOf(
      DatasetRecord(
        mapOf(
          "i8v" to listOf(-1, 0, 127),
          "f16v" to listOf(1.0f, -2.0f),
          "boolv" to listOf(true, false),
        ),
      ),
      DatasetRecord(
        mapOf(
          "i8v" to listOf(10, 20, 30),
          "f16v" to listOf(0.5f, 0.25f),
          "boolv" to listOf(false, true),
        ),
      ),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("I8", headers["i8v"]!!.dtype)
    assertEquals(listOf(2, 3), headers["i8v"]!!.shape)
    assertEquals("F16", headers["f16v"]!!.dtype)
    assertEquals(listOf(2, 2), headers["f16v"]!!.shape)
    assertEquals("BOOL", headers["boolv"]!!.dtype)
    assertEquals(listOf(2, 2), headers["boolv"]!!.shape)

    assertEquals(
      listOf(1.0f, -2.0f, 0.5f, 0.25f),
      readShorts(outputPath, "f16v").map { SafetensorsInspector.halfToFloat(it) },
    )
    assertEquals(
      listOf<Byte>(-1, 0, 127, 10, 20, 30),
      readBytes(outputPath, headers["i8v"]!!.dataStart, headers["i8v"]!!.dataEnd).toList(),
    )
  }

  @Test
  fun `materialize writes bool column as bytes`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("flag" to FieldDescriptor(DataType.BOOL))
    val records = listOf(
      DatasetRecord(mapOf("flag" to true)),
      DatasetRecord(mapOf("flag" to false)),
      DatasetRecord(mapOf("flag" to true)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val header = SafetensorsInspector.readHeader(outputPath).first { it.name == "flag" }
    assertEquals("BOOL", header.dtype)
    assertEquals(listOf(3), header.shape)
    val bytes = readBytes(outputPath, header.dataStart, header.dataEnd)
    assertEquals(listOf<Byte>(1, 0, 1), bytes.toList())
  }

  @Test
  fun `materialize writes float16 and round-trips representable values`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT16))
    val values = listOf(1.0f, 0.5f, -2.0f, 0.25f, 100.0f, 3.5f)
    val records = values.map { DatasetRecord(mapOf("x" to it)) }

    DatasetMaterializer.materialize(records, schema, outputPath)

    val header = SafetensorsInspector.readHeader(outputPath).first { it.name == "x" }
    assertEquals("F16", header.dtype)
    assertEquals(listOf(values.size), header.shape)

    val shorts = readShorts(outputPath, "x")
    for (i in values.indices) {
      assertEquals(values[i], SafetensorsInspector.halfToFloat(shorts[i]), 0.0f, "value $i")
    }
  }

  @Test
  fun `materialize float16 handles zero inf nan and overflow`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT16))
    val records = listOf(
      DatasetRecord(mapOf("x" to 0.0f)),
      DatasetRecord(mapOf("x" to Float.POSITIVE_INFINITY)),
      DatasetRecord(mapOf("x" to Float.NEGATIVE_INFINITY)),
      DatasetRecord(mapOf("x" to Float.NaN)),
      DatasetRecord(mapOf("x" to 70000.0f)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val d = readShorts(outputPath, "x").map { SafetensorsInspector.halfToFloat(it) }
    assertEquals(0.0f, d[0])
    assertEquals(Float.POSITIVE_INFINITY, d[1])
    assertEquals(Float.NEGATIVE_INFINITY, d[2])
    assertTrue(d[3].isNaN())
    assertEquals(Float.POSITIVE_INFINITY, d[4])
  }

  @Test
  fun `materialize float16 rounds non-representable value to nearest`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT16))

    DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to 0.1f))), schema, outputPath)

    val decoded = SafetensorsInspector.halfToFloat(readShorts(outputPath, "x")[0])
    assertEquals(0.1f, decoded, 0.001f)
  }

  @Test
  fun `materialize float16 encodes subnormals and rounds halfway to even`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT16))
    val smallest = 5.9604645e-8f      // 2^-24  -> smallest subnormal, bits 0x0001
    val belowHalf = smallest / 2f     // 2^-25  -> exactly halfway to 0, rounds to even 0x0000
    val aboveHalf = smallest * 1.5f   // 3*2^-25 -> exactly halfway, rounds to even 0x0002
    val records = listOf(smallest, belowHalf, aboveHalf).map { DatasetRecord(mapOf("x" to it)) }

    DatasetMaterializer.materialize(records, schema, outputPath)

    val shorts = readShorts(outputPath, "x")
    assertEquals(0x0001.toShort(), shorts[0])
    assertEquals(0x0000.toShort(), shorts[1])
    assertEquals(0x0002.toShort(), shorts[2])
  }

  @Test
  fun `materialize writes bfloat16 and round-trips representable values`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.BFLOAT16))
    val values = listOf(1.0f, -2.0f, 0.5f, 100.0f, 256.0f, 3.5f, 0.0f)
    val records = values.map { DatasetRecord(mapOf("x" to it)) }

    DatasetMaterializer.materialize(records, schema, outputPath)

    val header = SafetensorsInspector.readHeader(outputPath).first { it.name == "x" }
    assertEquals("BF16", header.dtype)

    val shorts = readShorts(outputPath, "x")
    for (i in values.indices) {
      assertEquals(values[i], SafetensorsInspector.bfloat16ToFloat(shorts[i]), 0.0f, "value $i")
    }
  }

  @Test
  fun `materialize throws on int8 overflow`(@TempDir tempDir: Path) = runTest {
    val schema = mapOf("x" to FieldDescriptor(DataType.INT8))
    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to 200))), schema, tempDir.resolve("o.safetensors"))
    }
    assertEquals(FailureReason.DATASET_FIELD_INVALID, (ex as DatasetFieldFailure).reason)
  }

  @Test
  fun `materialize throws on int16 overflow`(@TempDir tempDir: Path) = runTest {
    val schema = mapOf("x" to FieldDescriptor(DataType.INT16))
    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to 40000))), schema, tempDir.resolve("o.safetensors"))
    }
    assertEquals(FailureReason.DATASET_FIELD_INVALID, (ex as DatasetFieldFailure).reason)
  }

  @Test
  fun `materialize throws on uint8 out of range`(@TempDir tempDir: Path) = runTest {
    val schema = mapOf("x" to FieldDescriptor(DataType.UINT8))
    assertTrue(
      assertFailsWith<IllegalArgumentException> {
        DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to -1))), schema, tempDir.resolve("a.safetensors"))
      }.let { it is DatasetFieldFailure && it.reason == FailureReason.DATASET_FIELD_INVALID },
    )
    assertTrue(
      assertFailsWith<IllegalArgumentException> {
        DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to 256))), schema, tempDir.resolve("b.safetensors"))
      }.let { it is DatasetFieldFailure && it.reason == FailureReason.DATASET_FIELD_INVALID },
    )
  }

  @Test
  fun `materialize accepts numeric and boolean values for bool column`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("flag" to FieldDescriptor(DataType.BOOL))
    val records = listOf(
      DatasetRecord(mapOf("flag" to 1)),
      DatasetRecord(mapOf("flag" to 0)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val header = SafetensorsInspector.readHeader(outputPath).first { it.name == "flag" }
    assertEquals(listOf<Byte>(1, 0), readBytes(outputPath, header.dataStart, header.dataEnd).toList())
  }

  @Test
  fun `materialize writes string column with offsets data and metadata`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("name" to FieldDescriptor(DataType.STRING))
    val values = listOf("alice", "bob", "héllo", "")
    val records = values.map { DatasetRecord(mapOf("name" to it)) }

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    val offsets = headers["name.__offsets__"]!!
    assertEquals("I64", offsets.dtype)
    assertEquals(listOf(values.size + 1), offsets.shape)
    val data = headers["name.__data__"]!!
    assertEquals("U8", data.dtype)
    val expectedBytes = values.sumOf { it.toByteArray(Charsets.UTF_8).size }
    assertEquals(listOf(expectedBytes), data.shape)

    assertEquals("name", SafetensorsInspector.readMetadata(outputPath)["string_columns"])
    assertEquals(values, decodeStringColumn(outputPath, "name", values.size))
  }

  @Test
  fun `string null mask distinguishes absent and null fields from empty strings`(@TempDir tempDir: Path) = runTest {
    val output = tempDir.resolve("strings.safetensors")
    val records = listOf(DatasetRecord(emptyMap()), DatasetRecord(mapOf("s" to null)),
      DatasetRecord(mapOf("s" to "")), DatasetRecord(mapOf("s" to "é\u0000界")))
    DatasetMaterializer.materialize(records, mapOf("s" to FieldDescriptor(DataType.STRING)), output)
    assertEquals(listOf("", "", "", "é\u0000界"), decodeStringColumn(output, "s", 4))
    assertEquals("s", SafetensorsInspector.readMetadata(output)["null_columns"])
    val mask = SafetensorsInspector.readHeader(output).first { it.name == "s.__null__" }
    assertEquals(listOf<Byte>(1, 1, 0, 0), readBytes(output, mask.dataStart, mask.dataEnd).toList())
  }

  @Test
  fun `materialize writes empty string dataset`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("s" to FieldDescriptor(DataType.STRING))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals(listOf(1), headers["s.__offsets__"]!!.shape)
    assertEquals(listOf(0), headers["s.__data__"]!!.shape)
    assertEquals("s", SafetensorsInspector.readMetadata(outputPath)["string_columns"])
  }

  @Test
  fun `materialize writes categorical column as int64 with metadata`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "label" to FieldDescriptor(DataType.INT64, categorical = true),
      "value" to FieldDescriptor(DataType.FLOAT32),
    )
    val records = listOf(
      DatasetRecord(mapOf("label" to 0L, "value" to 1.0f)),
      DatasetRecord(mapOf("label" to 2L, "value" to 2.0f)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("I64", headers["label"]!!.dtype)
    assertEquals("F32", headers["value"]!!.dtype)
    val meta = SafetensorsInspector.readMetadata(outputPath)
    assertEquals("label", meta["categorical_columns"])
    assertFalse(meta.containsKey("string_columns"))
  }

  @Test
  fun `materialize writes mixed numeric string and categorical schema`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "f" to FieldDescriptor(DataType.FLOAT32),
      "flag" to FieldDescriptor(DataType.BOOL),
      "cat" to FieldDescriptor(DataType.INT64, categorical = true),
      "txt" to FieldDescriptor(DataType.STRING),
    )
    val records = listOf(
      DatasetRecord(mapOf("f" to 1.0f, "flag" to true, "cat" to 3L, "txt" to "a")),
      DatasetRecord(mapOf("f" to 2.0f, "flag" to false, "cat" to 5L, "txt" to "bb")),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("F32", headers["f"]!!.dtype)
    assertEquals("BOOL", headers["flag"]!!.dtype)
    assertEquals("I64", headers["cat"]!!.dtype)
    assertTrue(headers.containsKey("txt.__offsets__"))
    assertTrue(headers.containsKey("txt.__data__"))

    val meta = SafetensorsInspector.readMetadata(outputPath)
    assertEquals("txt", meta["string_columns"])
    assertEquals("cat", meta["categorical_columns"])

    assertEquals(listOf("a", "bb"), decodeStringColumn(outputPath, "txt", 2))
  }

  private fun readBytes(path: Path, start: Long, end: Long): ByteArray {
    FileChannel.open(path, StandardOpenOption.READ).use { ch ->
      val buf = ByteBuffer.allocate((end - start).toInt())
      ch.position(start)
      ch.read(buf)
      return buf.array()
    }
  }

  private fun readShorts(path: Path, field: String): ShortArray {
    val header = SafetensorsInspector.readHeader(path).first { it.name == field }
    val sb = ByteBuffer.wrap(readBytes(path, header.dataStart, header.dataEnd))
      .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return ShortArray(sb.remaining()).also { sb.get(it) }
  }

  private fun readFloats(path: Path, field: String): FloatArray {
    val header = SafetensorsInspector.readHeader(path).first { it.name == field }
    val fb = ByteBuffer.wrap(readBytes(path, header.dataStart, header.dataEnd))
      .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(fb.remaining()).also { fb.get(it) }
  }

  private fun decodeStringColumn(path: Path, field: String, numRecords: Int): List<String> {
    val headers = SafetensorsInspector.readHeader(path).associateBy { it.name }
    val offHeader = headers["$field.__offsets__"]!!
    val datHeader = headers["$field.__data__"]!!
    val offsets = ByteBuffer.wrap(readBytes(path, offHeader.dataStart, offHeader.dataEnd))
      .order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
    val data = readBytes(path, datHeader.dataStart, datHeader.dataEnd)
    return (0 until numRecords).map { i ->
      val start = offsets.get(i).toInt()
      val end = offsets.get(i + 1).toInt()
      String(data, start, end - start, Charsets.UTF_8)
    }
  }
  @Test
  fun `a null field is written as the type zero with a null mask`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32), "n" to FieldDescriptor(DataType.INT64))
    val records = listOf(
      DatasetRecord(mapOf("x" to 1.5f, "n" to 7L)),
      DatasetRecord(mapOf("x" to null, "n" to 8L)),
      DatasetRecord(mapOf("n" to 9L)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertTrue(headers.containsKey("x.__null__"), "a column with nulls gets a mask tensor")
    assertFalse(headers.containsKey("n.__null__"), "a dense column pays for no mask")
    assertEquals("x", SafetensorsInspector.readMetadata(outputPath)["null_columns"])
    assertEquals(listOf(3), headers.getValue("x.__null__").shape)
    assertEquals("BOOL", headers.getValue("x.__null__").dtype)
    // absent and explicitly null are both null, and both leave the zero in the value slot
    assertEquals(listOf<Byte>(0, 1, 1), readBytes(outputPath, headers.getValue("x.__null__").dataStart, headers.getValue("x.__null__").dataEnd).toList())
    assertEquals(listOf(1.5f, 0.0f, 0.0f), readFloats(outputPath, "x").toList())
  }

  @Test
  fun `a dataset with no nulls carries no null metadata`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(listOf(DatasetRecord(mapOf("x" to 1.0f))), schema, outputPath)

    assertFalse(SafetensorsInspector.readMetadata(outputPath).containsKey("null_columns"))
    assertFalse(SafetensorsInspector.readHeader(outputPath).any { it.name.endsWith(".__null__") })
  }

}
