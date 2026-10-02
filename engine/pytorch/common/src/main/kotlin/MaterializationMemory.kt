package org.jetbrains.ifed.engine.pytorch.common

import org.jetbrains.ifed.engine.api.common.*

class MaterializationLimitException : IllegalArgumentException(
  "DATASET_MEMORY_LIMIT: Dataset preparation exceeds its configured memory budget."
), DiagnosedFailure {
  override val reason = FailureReason.DATASET_MEMORY_LIMIT
  override val stage = ExecutionStage.DATASET_MATERIALIZATION
}

class DatasetSizeLimitException : IllegalArgumentException(
  "DATASET_SIZE_LIMIT: Dataset dimensions exceed supported array sizes."
), DiagnosedFailure {
  override val reason = FailureReason.DATASET_SIZE_LIMIT
  override val stage = ExecutionStage.DATASET_MATERIALIZATION
}

internal fun checkedSizeAdd(a: Long, b: Long): Long = try {
  Math.addExact(a, b)
} catch (_: ArithmeticException) {
  throw DatasetSizeLimitException()
}

internal fun checkedSizeMultiply(a: Long, b: Long): Long = try {
  Math.multiplyExact(a, b)
} catch (_: ArithmeticException) {
  throw DatasetSizeLimitException()
}

internal class MaterializationMemory(
  private val schema: Map<String, FieldDescriptor>,
  private val limitBytes: Long,
) {
  companion object {
    const val MAX_ARRAY_ELEMENTS = Int.MAX_VALUE - 8
  }

  init {
    require(limitBytes > 0) { "Materialization memory budget must be positive" }
  }

  val maxRecords: Int = schema.values.minOf { MAX_ARRAY_ELEMENTS / it.elementsPerRecord }
  private val fixedBytes = schema.keys.fold(1024L * 1024) { sum, name ->
    checkedSizeAdd(sum, checkedSizeAdd(1024, checkedSizeMultiply(name.length.toLong(), 32)))
  }
  private var stringBytes = 0L
  private var retainedArrayBytes = 0L

  fun capacity(records: Long): Int {
    if (records < 0 || records > maxRecords) throw DatasetSizeLimitException()
    return records.toInt()
  }

  fun elements(records: Int, field: FieldDescriptor): Int {
    val size = checkedSizeMultiply(records.toLong(), field.elementsPerRecord.toLong())
    if (size > MAX_ARRAY_ELEMENTS || size < 0) throw DatasetSizeLimitException()
    return size.toInt()
  }

  private fun arrayBytes(elements: Long, width: Int): Long {
    val bytes = checkedSizeAdd(24, checkedSizeMultiply(elements, width.toLong()))
    return checkedSizeAdd(bytes, 7) / 8 * 8
  }

  private fun columnBytes(records: Int): Long = schema.values.fold(0L) { sum, field ->
    val width = if (field.dtype == DataType.STRING) 8 else field.dtype.byteSize
    val values = arrayBytes(elements(records, field).toLong(), width)
    // Reserve every row mask, including masks not yet needed by dense columns.
    checkedSizeAdd(sum, checkedSizeAdd(values, arrayBytes(records.toLong(), 1)))
  }

  private fun check(bytes: Long) {
    if (bytes > limitBytes) throw MaterializationLimitException()
  }

  fun checkAllocation(records: Int, growing: Boolean = false) {
    val nextArrayBytes = columnBytes(records)
    val arrays = checkedSizeAdd(nextArrayBytes, if (growing) retainedArrayBytes else 0)
    check(checkedSizeAdd(fixedBytes, checkedSizeAdd(arrays, stringBytes)))
    retainedArrayBytes = nextArrayBytes
  }

  fun retainString(value: String) {
    stringBytes = checkedSizeAdd(stringBytes, checkedSizeAdd(48, checkedSizeMultiply(value.length.toLong(), 2)))
    check(checkedSizeAdd(fixedBytes, checkedSizeAdd(retainedArrayBytes, stringBytes)))
  }

  fun checkEncoding(characters: Int) {
    val upperBytes = checkedSizeMultiply(characters.toLong(), 3)
    if (upperBytes > MAX_ARRAY_ELEMENTS) throw DatasetSizeLimitException()
    val scratch = checkedSizeAdd(48, checkedSizeMultiply(characters.toLong(), 6))
    check(checkedSizeAdd(fixedBytes, checkedSizeAdd(retainedArrayBytes, checkedSizeAdd(stringBytes, scratch))))
  }
}
