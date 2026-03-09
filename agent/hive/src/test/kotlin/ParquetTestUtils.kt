package org.jetbrains.ifed.agent.hive

import org.apache.avro.SchemaBuilder
import org.apache.avro.generic.GenericData
import org.apache.avro.generic.GenericRecordBuilder
import org.apache.parquet.avro.AvroParquetWriter
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.LocalOutputFile
import java.nio.file.Path

/**
 * Shared test helper for writing parquet files without Hadoop dependencies.
 */
class ParquetFileBuilder(private val path: Path) {

  private val fieldBuilders = mutableListOf<(SchemaBuilder.FieldAssembler<org.apache.avro.Schema>) -> SchemaBuilder.FieldAssembler<org.apache.avro.Schema>>()
  private val rows = mutableListOf<Map<String, Any?>>()

  fun intField(name: String) {
    fieldBuilders.add { it.name(name).type().intType().noDefault() }
  }

  fun floatField(name: String) {
    fieldBuilders.add { it.name(name).type().floatType().noDefault() }
  }

  fun doubleField(name: String) {
    fieldBuilders.add { it.name(name).type().doubleType().noDefault() }
  }

  fun longField(name: String) {
    fieldBuilders.add { it.name(name).type().longType().noDefault() }
  }

  fun stringField(name: String) {
    fieldBuilders.add { it.name(name).type().stringType().noDefault() }
  }

  fun bytesField(name: String) {
    fieldBuilders.add { it.name(name).type().bytesType().noDefault() }
  }

  fun row(vararg pairs: Pair<String, Any?>) {
    rows.add(pairs.toMap())
  }

  fun finish() {
    var assembler: SchemaBuilder.FieldAssembler<org.apache.avro.Schema> =
      SchemaBuilder.record("Row").namespace("test").fields()
    for (fb in fieldBuilders) {
      assembler = fb(assembler)
    }
    val schema = assembler.endRecord()

    val outputFile = LocalOutputFile(path)
    AvroParquetWriter.builder<GenericData.Record>(outputFile)
      .withSchema(schema)
      .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
      .build()
      .use { writer ->
        for (row in rows) {
          val record = GenericRecordBuilder(schema).apply {
            for ((k, v) in row) set(k, v)
          }.build()
          writer.write(record)
        }
      }
  }
}

fun writeParquet(path: Path, block: ParquetFileBuilder.() -> Unit) {
  ParquetFileBuilder(path).apply(block).finish()
}
