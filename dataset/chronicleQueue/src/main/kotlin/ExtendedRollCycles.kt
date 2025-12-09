package org.jetbrains.ifed.dataset.chronicleQueue

import net.openhft.chronicle.queue.RollCycle
import net.openhft.chronicle.queue.RollCycle.MAX_INDEX_COUNT
import net.openhft.chronicle.queue.rollcycles.RollCycleArithmetic

enum class ExtendedRollCycles(
  private val format: String,
  private val lengthInMillis: Int,
  indexCount: Int,
  indexSpacing: Int,
  private val defaultEpoch: Int = 0
) : RollCycle {
  SECONDLY("yyyyMMdd-HHmmss'T'", 1000, MAX_INDEX_COUNT, 4);

  private val arithmetic: RollCycleArithmetic = RollCycleArithmetic.of(indexCount, indexSpacing)
  private val maxMessagesPerCycle: Long = arithmetic.maxMessagesPerCycle()

  override fun maxMessagesPerCycle() = maxMessagesPerCycle
  override fun format() = format
  override fun lengthInMillis() = lengthInMillis
  override fun defaultEpoch() = defaultEpoch
  override fun defaultIndexCount() = arithmetic.indexCount()
  override fun defaultIndexSpacing() = arithmetic.indexSpacing()
  override fun toIndex(cycle: Int, sequenceNumber: Long) = arithmetic.toIndex(cycle, sequenceNumber)
  override fun toSequenceNumber(index: Long) = arithmetic.toSequenceNumber(index)
  override fun toCycle(index: Long) = arithmetic.toCycle(index)
}
