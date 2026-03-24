package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.io.BufferedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText

enum class DataType(val safetensorsName: String, val byteSize: Int) {
  FLOAT32("F32", 4),
  FLOAT64("F64", 8),
  INT32("I32", 4),
  INT64("I64", 8),
}

data class FieldDescriptor(
  val dtype: DataType,
  val elementsPerRecord: Int = 1,
) {
  init {
    require(elementsPerRecord >= 1) { "elementsPerRecord must be >= 1" }
  }
}

data class BuilderDescriptor(
  val functionName: String,
  val baseDataset: String?,
  val outputSchema: Map<String, FieldDescriptor>,
)

data class PlanConfig(
  val modelClass: String,
  val datasets: Map<String, Map<String, FieldDescriptor>>,
  val builders: Map<String, BuilderDescriptor> = emptyMap(),
)

fun parsePlanConfig(configJsonPath: Path): PlanConfig {
  require(configJsonPath.exists()) { "config.json not found: $configJsonPath" }
  return parsePlanConfigFromJson(configJsonPath.readText())
}

private val objectMapper = ObjectMapper().registerKotlinModule()

fun parsePlanConfigFromJson(jsonText: String): PlanConfig {
  @Suppress("UNCHECKED_CAST")
  val json = objectMapper.readValue(jsonText, Map::class.java) as Map<String, Any?>
  return jsonToPlanConfig(json)
}

fun jsonToPlanConfig(json: Map<String, Any?>): PlanConfig {
  val modelClass = json["model_class"] as? String ?: ""
  @Suppress("UNCHECKED_CAST")
  val datasetsJson = json["datasets"] as? Map<String, Any?> ?: emptyMap()
  val builders = mutableMapOf<String, BuilderDescriptor>()
  val datasets = datasetsJson.mapValues { (dsName, dsAny) ->
    @Suppress("UNCHECKED_CAST")
    val ds = dsAny as Map<String, Any?>
    val fields = mutableMapOf<String, FieldDescriptor>()
    @Suppress("UNCHECKED_CAST")
    val inputList = ds["input"] as? List<Map<String, Any?>> ?: emptyList()
    for (field in inputList) {
      val name = field["name"] as String
      fields[name] = toFieldDescriptor(field)
    }
    @Suppress("UNCHECKED_CAST")
    val target = ds["target"] as? Map<String, Any?>
    if (target != null) {
      val name = target["name"] as String
      fields[name] = toFieldDescriptor(target)
    }
    @Suppress("UNCHECKED_CAST")
    val builderJson = ds["builder"] as? Map<String, Any?>
    if (builderJson != null) {
      val funcName = builderJson["function_name"] as String
      val baseDataset = builderJson["base_dataset"] as? String
      @Suppress("UNCHECKED_CAST")
      val outputSchemaList = builderJson["output_schema"] as? List<Map<String, Any?>> ?: emptyList()
      val outputSchema = outputSchemaList.associate { f ->
        val name = f["name"] as String
        name to toFieldDescriptor(f)
      }
      builders[dsName] = BuilderDescriptor(funcName, baseDataset, outputSchema)
    }
    fields.toMap()
  }
  return PlanConfig(modelClass, datasets, builders)
}

private fun toFieldDescriptor(field: Map<String, Any?>): FieldDescriptor {
  val dtypeStr = field["dtype"] as? String ?: "FLOAT32"
  val dtype = when (dtypeStr.uppercase()) {
    "FLOAT32" -> DataType.FLOAT32
    "FLOAT64" -> DataType.FLOAT64
    "INT32" -> DataType.INT32
    "INT64" -> DataType.INT64
    else -> error("Unsupported DType: $dtypeStr")
  }
  @Suppress("UNCHECKED_CAST")
  val dims = field["dims"] as? List<Number> ?: emptyList()
  val totalElements = if (dims.isEmpty()) 1 else dims.map { it.toInt() }.reduce { a, b -> a * b }
  return FieldDescriptor(dtype, totalElements)
}

/**
 * Materializes a DatasetReader into safetensors format.
 * Each field becomes a named tensor: shape numRecords for scalars,
 * [numRecords, elementsPerRecord] for vectors.
 *
 * Uses [DatasetReader.count] to pre-allocate column arrays, then streams
 * records via [DatasetReader.iterate] in a single pass — no List<DatasetRecord>
 * held in memory.
 */
object DatasetMaterializer {

  /**
   * Materialize a DatasetReader into a safetensors file.
   * Returns the number of records written.
   */
  suspend fun materialize(
    reader: DatasetReader,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
  ): Long = withContext(Dispatchers.IO) {
    require(schema.isNotEmpty()) { "schema must not be empty" }
    val numRecords = reader.count()
    val sortedFields = schema.entries.sortedBy { it.key }
    Files.createDirectories(outputPath.parent)

    // Pre-allocate column arrays
    val columns = sortedFields.map { (_, desc) ->
      val totalElements = numRecords.toInt() * desc.elementsPerRecord
      allocateColumn(desc.dtype, totalElements)
    }

    // Single-pass: stream records into column arrays
    val indices = IntArray(sortedFields.size)
    for (record in reader.iterate()) {
      for ((colIdx, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        for (v in fieldValues(record, name, desc)) {
          writeToColumn(columns[colIdx], indices[colIdx], desc.dtype, toNumber(v, name), name)
          indices[colIdx]++
        }
      }
    }

    // Write a safetensors file
    writeSafetensors(outputPath, numRecords, sortedFields, columns)
    numRecords
  }

  /**
   * Materialize from a preloaded list. Convenience for tests.
   */
  suspend fun materialize(
    records: List<DatasetRecord>,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
  ): Long = withContext(Dispatchers.IO) {
    require(schema.isNotEmpty()) { "schema must not be empty" }
    val numRecords = records.size.toLong()
    val sortedFields = schema.entries.sortedBy { it.key }
    Files.createDirectories(outputPath.parent)

    val columns = sortedFields.map { (_, desc) ->
      val totalElements = records.size * desc.elementsPerRecord
      allocateColumn(desc.dtype, totalElements)
    }

    val indices = IntArray(sortedFields.size)
    for (record in records) {
      for ((colIdx, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        for (v in fieldValues(record, name, desc)) {
          writeToColumn(columns[colIdx], indices[colIdx], desc.dtype, toNumber(v, name), name)
          indices[colIdx]++
        }
      }
    }

    writeSafetensors(outputPath, numRecords, sortedFields, columns)
    numRecords
  }

  private fun allocateColumn(dtype: DataType, totalElements: Int): Any = when (dtype) {
    DataType.FLOAT32 -> FloatArray(totalElements)
    DataType.FLOAT64 -> DoubleArray(totalElements)
    DataType.INT32 -> IntArray(totalElements)
    DataType.INT64 -> LongArray(totalElements)
  }

  private fun writeToColumn(column: Any, index: Int, dtype: DataType, value: Number, fieldName: String) {
    when (dtype) {
      DataType.FLOAT32 -> (column as FloatArray)[index] = value.toFloat()
      DataType.FLOAT64 -> (column as DoubleArray)[index] = value.toDouble()
      DataType.INT32 -> {
        val long = value.toLong()
        require(long in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
          "Field '$fieldName': value $long overflows INT32"
        }
        (column as IntArray)[index] = long.toInt()
      }

      DataType.INT64 -> (column as LongArray)[index] = value.toLong()
    }
  }

  private fun writeSafetensors(
    outputPath: Path,
    numRecords: Long,
    sortedFields: List<Map.Entry<String, FieldDescriptor>>,
    columns: List<Any>,
  ) {
    val tmpPath = outputPath.resolveSibling("${outputPath.fileName}.tmp")
    try {
      // Build safetensors header
      val headerEntries = mutableListOf<String>()
      var dataOffset = 0L
      for ((_, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        val nbytes = numRecords * desc.elementsPerRecord * desc.dtype.byteSize
        val shape = if (desc.elementsPerRecord == 1) "[$numRecords]" else "[$numRecords,${desc.elementsPerRecord}]"
        headerEntries.add(
          "\"$name\":{\"dtype\":\"${desc.dtype.safetensorsName}\",\"shape\":$shape,\"data_offsets\":[$dataOffset,${dataOffset + nbytes}]}"
        )
        dataOffset += nbytes
      }
      val headerBytes = "{${headerEntries.joinToString(",")}}".toByteArray(Charsets.UTF_8)

      BufferedOutputStream(Files.newOutputStream(tmpPath), 256 * 1024).use { out ->
        val sizeBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        sizeBuf.putLong(headerBytes.size.toLong())
        out.write(sizeBuf.array())
        out.write(headerBytes)

        val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        for ((idx, entry) in sortedFields.withIndex()) {
          writeColumn(out, columns[idx], entry.value.dtype, scratch)
        }
      }

      Files.move(tmpPath, outputPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: Exception) {
      Files.deleteIfExists(tmpPath)
      throw e
    }
  }

  private fun fieldValues(record: DatasetRecord, name: String, desc: FieldDescriptor): List<Any?> {
    val value = record.fields[name]
      ?: throw IllegalArgumentException("Field '$name': missing from record")
    if (desc.elementsPerRecord == 1) {
      if (value is List<*>) {
        throw IllegalArgumentException(
          "Field '$name': expected scalar value for elementsPerRecord=1, got List of size ${value.size}",
        )
      }
      return listOf(value)
    }
    val list = value as? List<*>
      ?: throw IllegalArgumentException(
        "Field '$name': expected List for elementsPerRecord=${desc.elementsPerRecord}, got ${value::class.simpleName}",
      )
    require(list.size == desc.elementsPerRecord) {
      "Field '$name': expected ${desc.elementsPerRecord} elements, got ${list.size}"
    }
    return list
  }

  private fun writeColumn(out: BufferedOutputStream, column: Any, dtype: DataType, scratch: ByteBuffer) {
    when (dtype) {
      DataType.FLOAT32 -> for (v in column as FloatArray) {
        scratch.clear(); scratch.putFloat(v); out.write(scratch.array(), 0, 4)
      }

      DataType.FLOAT64 -> for (v in column as DoubleArray) {
        scratch.clear(); scratch.putDouble(v); out.write(scratch.array(), 0, 8)
      }

      DataType.INT32 -> for (v in column as IntArray) {
        scratch.clear(); scratch.putInt(v); out.write(scratch.array(), 0, 4)
      }

      DataType.INT64 -> for (v in column as LongArray) {
        scratch.clear(); scratch.putLong(v); out.write(scratch.array(), 0, 8)
      }
    }
  }

  private fun toNumber(v: Any?, field: String): Number = v as? Number
    ?: throw IllegalArgumentException(
      "Field '$field': expected numeric, got ${v?.let { it::class.simpleName } ?: "null"}",
    )
}
