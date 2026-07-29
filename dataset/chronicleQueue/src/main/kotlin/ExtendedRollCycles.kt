package org.jetbrains.ifed.dataset.chronicleQueue

import net.openhft.chronicle.queue.RollCycle
import net.openhft.chronicle.queue.RollCycle.MAX_INDEX_COUNT
import net.openhft.chronicle.queue.RollCycles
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

  init {
    // Chronicle recovers a cycle by matching queue file names against RollCycles.all(), which excludes
    // this enum, so a format no stock cycle shares makes every dataset written with it unreadable
    require(RollCycles.all().any { it.format() == format }) {
      "Roll cycle $name uses format '$format', which no entry of RollCycles.all() shares: " +
        "queue files written with it cannot be read back once metadata.cq4t is gone"
    }
  }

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
