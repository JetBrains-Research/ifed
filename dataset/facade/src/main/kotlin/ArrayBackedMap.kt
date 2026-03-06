package org.jetbrains.ifed.dataset.facade

// todo: move to common
class ArrayBackedMap(
  private val ks: Array<String>,
  private val vs: Array<Any?>,
) : AbstractMap<String, Any?>() {

  private val n = ks.size

  private val entryViews: Array<Map.Entry<String, Any?>> =
    Array(n) { i ->
      object : Map.Entry<String, Any?> {
        override val key: String get() = ks[i]
        override val value: Any? get() = vs[i]
      }
    }

  private val entriesView: Set<Map.Entry<String, Any?>> =
    object : AbstractSet<Map.Entry<String, Any?>>() {
      override val size: Int get() = n
      override fun iterator(): Iterator<Map.Entry<String, Any?>> =
        object : Iterator<Map.Entry<String, Any?>> {
          private var i = 0
          override fun hasNext() = i < n
          override fun next() = entryViews[i++]
        }
    }

  override val entries: Set<Map.Entry<String, Any?>> get() = entriesView
  override val size: Int get() = n

  override fun get(key: String): Any? {
    var i = 0
    while (i < n) {
      if (ks[i] == key) return vs[i]
      i++
    }
    return null
  }

  override fun containsKey(key: String): Boolean {
    var i = 0
    while (i < n) {
      if (ks[i] == key) return true
      i++
    }
    return false
  }
}
