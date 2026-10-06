package org.jetbrains.ifed.population

import org.jetbrains.ifed.common.std.NoArg

@NoArg
data class VersionRange(
  val min: Version,
  val max: Version,
) {
  init {
    require(min <= max) { "Invalid version range: min ($min) must be <= max ($max)" }
  }

  /**
   * Checks if a version falls within this range (inclusive)
   */
  fun contains(version: Version): Boolean = version in min..max

  override fun toString(): String = when {
    min == max -> min.toString()
    min.major == 0 && min.minor == 0 && min.patch == 0 &&
      max.major == Int.MAX_VALUE && max.minor == Int.MAX_VALUE && max.patch == Int.MAX_VALUE -> "*"

    min.major == 0 && min.minor == 0 && min.patch == 0 -> "..$max"
    max.major == Int.MAX_VALUE && max.minor == Int.MAX_VALUE && max.patch == Int.MAX_VALUE -> "$min.."
    else -> "$min..$max"
  }

  companion object {
    internal val MIN_VERSION = Version(0, 0, 0)
    internal val MAX_VERSION = Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)

    /**
     * Parse version ranges from string patterns:
     * - "1.2.3" -> exact version (min=max=1.2.3)
     * - "1.2.*" -> wildcard patch (min=1.2.0, max=1.2.MAX)
     * - "1.*" or "1.*.*" -> wildcard minor and patch (min=1.0.0, max=1.MAX.MAX)
     * - "*" -> all versions (min=0.0.0, max=MAX.MAX.MAX)
     * - "1.2.3.." -> open-ended range (min=1.2.3, max=MAX.MAX.MAX)
     * - "..1.2.3" -> range from the beginning (min=0.0.0, max=1.2.3)
     * - "1.2.3..4.5.6" -> explicit range (min=1.2.3, max=4.5.6)
     * - "1.2.*..1.5.8" -> range with wildcard min (min=1.2.0, max=1.5.8)
     * - "1.2.3..1.5.*" -> range with wildcard max (min=1.2.3, max=1.5.MAX)
     * - "1.*..2.*" -> range with both wildcards (min=1.0.0, max=2.MAX.MAX)
     */
    fun of(versionSpec: String): VersionRange = when {
      versionSpec.contains("..") -> parseRangeSpec(versionSpec)
      versionSpec.contains("*") -> parseWildcardSpec(versionSpec)
      else -> parseExactVersion(versionSpec)
    }

    private fun parseRangeSpec(versionSpec: String): VersionRange {
      val parts = versionSpec.split("..")
      require(parts.size == 2) { "Invalid range format: $versionSpec" }

      val minVersion = when {
        parts[0].isEmpty() -> MIN_VERSION
        parts[0].contains("*") -> parseWildcardSpec(parts[0]).min
        else -> Version.parse(parts[0])
      }

      val maxVersion = when {
        parts[1].isEmpty() -> MAX_VERSION
        parts[1].contains("*") -> parseWildcardSpec(parts[1]).max
        else -> Version.parse(parts[1])
      }

      return VersionRange(minVersion, maxVersion)
    }

    private fun parseWildcardSpec(versionSpec: String): VersionRange {
      if (versionSpec == "*") {
        return VersionRange(MIN_VERSION, MAX_VERSION)
      }

      val parts = versionSpec.split(".")
      val wildcard = parts.indexOf("*")
      require(parts.size <= 3 && wildcard >= 0 &&
        parts.take(wildcard).all { part ->
          part.isNotEmpty() && part.all { it in '0'..'9' } && part.toIntOrNull() != null
        } && parts.drop(wildcard).all { it == "*" }
      ) {
        "Invalid wildcard version format '$versionSpec': expected at most 3 components, " +
          "with non-negative integers followed by '*' (e.g. '2.*' or '2.1.*')"
      }
      val major = parts[0].takeIf { it != "*" }?.toIntOrNull()
      val minor = parts.getOrNull(1)?.takeIf { it != "*" }?.toIntOrNull()
      val patch = parts.getOrNull(2)?.takeIf { it != "*" }?.toIntOrNull()

      return when {
        major == null -> VersionRange(MIN_VERSION, MAX_VERSION)
        minor == null -> VersionRange(
          Version(major, 0, 0),
          Version(major, Int.MAX_VALUE, Int.MAX_VALUE)
        )

        patch == null -> VersionRange(
          Version(major, minor, 0),
          Version(major, minor, Int.MAX_VALUE)
        )

        else -> VersionRange(
          Version(major, minor, patch),
          Version(major, minor, patch)
        )
      }
    }

    private fun parseExactVersion(versionSpec: String): VersionRange {
      val version = Version.parse(versionSpec)
      return VersionRange(version, version)
    }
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

  override fun toString(): String = "$major.$minor.$patch"

  companion object {
    fun parse(version: String): Version {
      require(version.isNotBlank()) { "Version string cannot be blank" }

      val parts = version.split(".")
      require(parts.size <= 3) { "Version must have at most 3 components: $version" }

      return try {
        Version(
          major = parts.getOrNull(0)?.toInt() ?: 0,
          minor = parts.getOrNull(1)?.toInt() ?: 0,
          patch = parts.getOrNull(2)?.toInt() ?: 0
        )
      } catch (e: NumberFormatException) {
        throw IllegalArgumentException("Invalid version format '$version': components must be integers", e)
      }
    }
  }
}

@NoArg
data class Population(
  val name: String,
  val cardinality: Int,
  val version: VersionRange,
)
