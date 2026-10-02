package org.jetbrains.ifed.engine.kotlin.common

import org.apache.commons.text.similarity.LevenshteinDistance
import org.jetbrains.ifed.dataset.api.DatasetEnumValue
import kotlin.reflect.KClass
import kotlin.reflect.KType

fun isTypeCompatible(value: Any?, type: KType): Boolean {
  if (value == null) {
    return type.isMarkedNullable
  }

  val cls = type.classifier as? KClass<*> ?: return false
  if (cls.isInstance(value)) return true
  if (value is DatasetEnumValue && cls.java.isEnum) return cls.java.enumConstants.any { (it as Enum<*>).name == value.name }
  return numericValue(value) != null && cls in numericTypes
}

fun numericValue(value: Any): Number? = when (value) {
  is Number -> value
  is UByte -> value.toInt()
  is UShort -> value.toInt()
  is UInt -> value.toLong()
  is Char -> value.code
  else -> null
}

private val numericTypes = setOf(
  Int::class, Long::class, Float::class, Double::class, Short::class, Byte::class
)

fun coerceNumber(value: Number, target: KClass<*>): Number = when (target) {
  Int::class -> value.toInt()
  Long::class -> value.toLong()
  Float::class -> value.toFloat()
  Double::class -> value.toDouble()
  Short::class -> value.toShort()
  Byte::class -> value.toByte()
  else -> throw IllegalArgumentException("Unsupported numeric type: ${target.simpleName}")
}

fun findSimilar(
  targetName: String,
  availableNames: Collection<String>,
  maxSuggestions: Int = 3
): List<String> {
  if (availableNames.isEmpty()) return emptyList()

  val levenshtein = LevenshteinDistance.getDefaultInstance()
  return availableNames
    .asSequence()
    .map { name ->
      val distance = levenshtein.apply(targetName.lowercase(), name.lowercase())
      val maxLen = maxOf(targetName.length, name.length)
      val similarity = 1.0 - (distance.toDouble() / maxLen)
      name to similarity
    }
    .filter { it.second > 0.3 } // Only suggest names with >30% similarity
    .sortedByDescending { it.second }
    .take(maxSuggestions)
    .map { it.first }
    .toList()
}

fun getTypeName(type: KClass<*>) = type.simpleName ?: type.qualifiedName ?: type.toString()
