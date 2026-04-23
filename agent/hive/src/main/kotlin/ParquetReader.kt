package org.jetbrains.ifed.agent.hive

import org.apache.avro.Schema
import org.apache.avro.generic.GenericData
import org.apache.avro.generic.GenericRecord
import org.apache.parquet.avro.AvroParquetReader
import org.apache.parquet.io.LocalInputFile
import java.nio.file.Path

/**
 * Reads Apache Parquet files and converts rows to flat record maps.
 *
 * Each row becomes a Map<String, Any> where:
 * - Numeric fields (INT32, INT64, FLOAT, DOUBLE) are converted to their JVM equivalents
 * - Binary/byte-array fields are converted to List<Int> (unsigned 0..255)
 * - Arrays are flattened to List<Any>
 */
object ParquetReader {

  fun inferSchema(path: Path): Map<String, String> {
    val inputFile = LocalInputFile(path)
    AvroParquetReader.builder<GenericRecord>(inputFile).build().use { reader ->
      val record = reader.read() ?: error("Parquet file is empty: $path")
      val result = linkedMapOf<String, String>()
      for (field in record.schema.fields) {
        val mapped = mapAvroType(field.schema()) ?: continue
        result[field.name()] = mapped
      }
      return result
    }
  }

  private fun mapAvroType(schema: Schema): String? = when (schema.type) {
    Schema.Type.INT -> "int32"
    Schema.Type.LONG -> "int64"
    Schema.Type.FLOAT -> "float32"
    Schema.Type.DOUBLE -> "float64"
    Schema.Type.BOOLEAN -> "bool"
    Schema.Type.STRING, Schema.Type.ENUM -> "string"
    Schema.Type.UNION -> {
      val nonNull = schema.types.firstOrNull { it.type != Schema.Type.NULL }
      if (nonNull != null) mapAvroType(nonNull) else null
    }
    Schema.Type.RECORD -> {
      val bytesField = schema.getField("bytes")
      if (bytesField != null) null else null
    }
    else -> null
  }

  fun readAsRecords(path: Path, limit: Int? = null): List<Map<String, Any>> {
    val inputFile = LocalInputFile(path)
    val records = mutableListOf<Map<String, Any>>()
    AvroParquetReader.builder<GenericRecord>(inputFile).build().use { reader ->
      var record = reader.read()
      while (record != null) {
        val map = linkedMapOf<String, Any>()
        for (field in record.schema.fields) {
          val value = record.get(field.name())
          if (value != null) {
            map[field.name()] = convertValue(value)
          }
        }
        records.add(map)
        if (limit != null && records.size >= limit) break
        record = reader.read()
      }
    }
    return records
  }

  private fun convertValue(value: Any): Any = when (value) {
    is Int -> value
    is Long -> value
    is Float -> value.toDouble()
    is Double -> value
    is Boolean -> value
    is java.nio.ByteBuffer -> {
      val bytes = ByteArray(value.remaining())
      value.get(bytes)
      bytes.map { it.toInt() and 0xFF }
    }
    is ByteArray -> value.map { it.toInt() and 0xFF }
    is GenericData.Array<*> -> value.filterNotNull().map { convertValue(it) }
    is GenericData.Record -> {
      // HuggingFace image columns use {"bytes": <data>, "path": null} structs
      val bytesField = value.schema.getField("bytes")
      if (bytesField != null && value.get("bytes") != null) {
        convertValue(value.get("bytes")!!)
      } else {
        val map = linkedMapOf<String, Any>()
        for (field in value.schema.fields) {
          val v = value.get(field.name())
          if (v != null) map[field.name()] = convertValue(v)
        }
        map
      }
    }
    is CharSequence -> value.toString()
    else -> value.toString()
  }
}
