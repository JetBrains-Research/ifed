package org.jetbrains.ifed.engine.kotlin

import org.apache.commons.text.similarity.LevenshteinDistance
import kotlin.reflect.KClass
import kotlin.reflect.KType

internal fun isTypeCompatible(value: Any?, type: KType): Boolean {
  if (value == null) {
    return type.isMarkedNullable
  }

  val cls = type.classifier as? KClass<*> ?: return false
  return cls.isInstance(value)
}

internal fun findSimilar(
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

internal fun getTypeName(type: KClass<*>) = type.simpleName ?: type.qualifiedName ?: type.toString()
