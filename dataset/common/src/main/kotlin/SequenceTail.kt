package org.jetbrains.ifed.dataset.common

/**
 * Returns a sequence containing the last [n] elements of the original sequence.
 * If [n] is non-positive, returns an empty sequence.
 *
 * Single-pass over the source: maintains a bounded ArrayDeque buffer that grows
 * naturally up to min(n, sourceSize). The source is not iterated until the
 * resulting sequence is consumed.
 */
fun <T> Sequence<T>.tail(n: Int): Sequence<T> {
  if (n <= 0) return emptySequence()
  val source = this
  return Sequence {
    val buffer = ArrayDeque<T>()
    for (item in source) {
      if (buffer.size == n) buffer.removeFirst()
      buffer.addLast(item)
    }
    buffer.iterator()
  }
}
