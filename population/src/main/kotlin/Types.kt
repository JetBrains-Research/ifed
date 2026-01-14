package org.jetbrains.ifed.population

import org.jetbrains.ifed.common.std.NoArg

@NoArg
data class VersionRange(
  val min: Version, // todo: optional
  val max: Version, // todo: optional
) {
  companion object {
    fun of(min: String, max: String? = null) = VersionRange(
      min = Version.parse(min),
      max = Version.parse(max ?: min)
    )
  }
}

@NoArg
data class Version(
  val major: Int,
  val minor: Int,
  val patch: Int,
) : Comparable<Version> {
  override fun compareTo(other: Version): Int = compareValuesBy(
    this, other, { it.major }, { it.minor }, { it.patch }
  )

  companion object {
    fun parse(version: String): Version {
      val parts = try {
        version.split(".").map { it.toInt() }
      } catch (e: Exception) {
        throw IllegalArgumentException("Invalid version format '$version': $e")
      }

      return Version(
        major = parts.getOrElse(0) { 0 },
        minor = parts.getOrElse(1) { 0 },
        patch = parts.getOrElse(2) { 0 }
      )
    }
  }
}

@NoArg
data class Population(
  val name: String,
  val cardinality: Int,
  val version: VersionRange,
)
