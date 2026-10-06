package org.jetbrains.ifed.population

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VersionRangeTest {

  @ParameterizedTest
  @ValueSource(strings = [
    "v2.*", "2x.*", "2.bad.*", "2.1x.*", "2147483648.*", "2.2147483648.*",
    "-2.*", "+2.*", "2.-1.*", "2.*.3", "*.2", "*.2.*",
    "2.1.3.*", "2.1.*.*", "**", "2*", "2.**", "2.*.", ".2.*", "2. .*",
    " 2.*", "2.* ", "٢.*",
  ])
  fun `malformed wildcard versions fail instead of broadening assignment`(spec: String) {
    val error = assertThrows<IllegalArgumentException> { VersionRange.of(spec) }
    assertTrue(error.message.orEmpty().contains("Invalid wildcard version format '$spec'"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["v2.*..3.*", "1.*..v2.*", "v2.*..", "..v2.*"])
  fun `malformed wildcard range endpoints are rejected`(spec: String) {
    val error = assertThrows<IllegalArgumentException> { VersionRange.of(spec) }
    assertTrue(error.message.orEmpty().contains("Invalid wildcard version format 'v2.*'"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["*", "*.*", "*.*.*"])
  fun `explicit all-version wildcards still match every version`(spec: String) {
    val range = VersionRange.of(spec)
    assertEquals(Version(0, 0, 0), range.min)
    assertEquals(Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `major wildcard matches only the requested major including numeric limits`() {
    val range = VersionRange.of("2.*")
    assertTrue(range.contains(Version(2, 0, 0)))
    assertTrue(range.contains(Version(2, Int.MAX_VALUE, Int.MAX_VALUE)))
    assertFalse(range.contains(Version(1, Int.MAX_VALUE, Int.MAX_VALUE)))
    assertFalse(range.contains(Version(3, 0, 0)))
    assertEquals(Version(Int.MAX_VALUE, 0, 0), VersionRange.of("2147483647.*").min)
  }

  @Test
  fun `parse exact version`() {
    val range = VersionRange.of("1.2.3")
    assertEquals(Version(1, 2, 3), range.min)
    assertEquals(Version(1, 2, 3), range.max)
    assertEquals("1.2.3", range.toString())
  }

  @Test
  fun `parse wildcard patch version`() {
    val range = VersionRange.of("1.2.*")
    assertEquals(Version(1, 2, 0), range.min)
    assertEquals(Version(1, 2, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `parse wildcard minor version`() {
    val range = VersionRange.of("1.*")
    assertEquals(Version(1, 0, 0), range.min)
    assertEquals(Version(1, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `parse wildcard minor with explicit notation`() {
    val range = VersionRange.of("1.*.*")
    assertEquals(Version(1, 0, 0), range.min)
    assertEquals(Version(1, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `parse all versions wildcard`() {
    val range = VersionRange.of("*")
    assertEquals(Version(0, 0, 0), range.min)
    assertEquals(Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
    assertEquals("*", range.toString())
  }

  @Test
  fun `parse open-ended range`() {
    val range = VersionRange.of("1.2.3..")
    assertEquals(Version(1, 2, 3), range.min)
    assertEquals(Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
    assertEquals("1.2.3..", range.toString())
  }

  @Test
  fun `parse range from beginning`() {
    val range = VersionRange.of("..1.2.3")
    assertEquals(Version(0, 0, 0), range.min)
    assertEquals(Version(1, 2, 3), range.max)
    assertEquals("..1.2.3", range.toString())
  }

  @Test
  fun `parse explicit range`() {
    val range = VersionRange.of("1.2.3..4.5.6")
    assertEquals(Version(1, 2, 3), range.min)
    assertEquals(Version(4, 5, 6), range.max)
    assertEquals("1.2.3..4.5.6", range.toString())
  }

  @Test
  fun `parse range with wildcard min`() {
    val range = VersionRange.of("1.2.*..1.5.8")
    assertEquals(Version(1, 2, 0), range.min)
    assertEquals(Version(1, 5, 8), range.max)
  }

  @Test
  fun `parse range with wildcard max`() {
    val range = VersionRange.of("1.2.3..1.5.*")
    assertEquals(Version(1, 2, 3), range.min)
    assertEquals(Version(1, 5, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `parse range with both wildcards`() {
    val range = VersionRange.of("1.*..2.*")
    assertEquals(Version(1, 0, 0), range.min)
    assertEquals(Version(2, Int.MAX_VALUE, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `parse complex wildcard range`() {
    val range = VersionRange.of("1.2.*..2.3.*")
    assertEquals(Version(1, 2, 0), range.min)
    assertEquals(Version(2, 3, Int.MAX_VALUE), range.max)
  }

  @Test
  fun `contains checks version within range`() {
    val range = VersionRange.of("1.2.0..1.4.0")

    assertTrue(range.contains(Version(1, 2, 0)), "Should include min boundary")
    assertTrue(range.contains(Version(1, 4, 0)), "Should include max boundary")
    assertTrue(range.contains(Version(1, 3, 0)), "Should include version in middle")
    assertTrue(range.contains(Version(1, 3, 5)), "Should include version with higher patch")

    assertFalse(range.contains(Version(1, 1, 9)), "Should exclude version below min")
    assertFalse(range.contains(Version(1, 4, 1)), "Should exclude version above max")
    assertFalse(range.contains(Version(0, 9, 9)), "Should exclude version with lower major")
    assertFalse(range.contains(Version(2, 0, 0)), "Should exclude version with higher major")
  }

  @Test
  fun `contains with exact version`() {
    val range = VersionRange.of("1.2.3")

    assertTrue(range.contains(Version(1, 2, 3)))
    assertFalse(range.contains(Version(1, 2, 2)))
    assertFalse(range.contains(Version(1, 2, 4)))
  }

  @Test
  fun `contains with wildcard range`() {
    val range = VersionRange.of("1.2.*")

    assertTrue(range.contains(Version(1, 2, 0)))
    assertTrue(range.contains(Version(1, 2, 100)))
    assertTrue(range.contains(Version(1, 2, Int.MAX_VALUE)))

    assertFalse(range.contains(Version(1, 1, 9)))
    assertFalse(range.contains(Version(1, 3, 0)))
  }

  @Test
  fun `contains with all versions`() {
    val range = VersionRange.of("*")

    assertTrue(range.contains(Version(0, 0, 0)))
    assertTrue(range.contains(Version(1, 2, 3)))
    assertTrue(range.contains(Version(999, 999, 999)))
    assertTrue(range.contains(Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)))
  }

  @Test
  fun `invalid range throws exception`() {
    // This should work because of the init check in VersionRange
    assertThrows<IllegalArgumentException> {
      VersionRange(Version(2, 0, 0), Version(1, 0, 0))
    }
  }

  @Test
  fun `version parse handles short notation`() {
    assertEquals(Version(1, 0, 0), Version.parse("1"))
    assertEquals(Version(1, 2, 0), Version.parse("1.2"))
    assertEquals(Version(1, 2, 3), Version.parse("1.2.3"))
  }

  @Test
  fun `version parse validates input`() {
    assertThrows<IllegalArgumentException> {
      Version.parse("")
    }

    assertThrows<IllegalArgumentException> {
      Version.parse("1.2.3.4")
    }

    assertThrows<IllegalArgumentException> {
      Version.parse("1.a.3")
    }

    assertThrows<IllegalArgumentException> {
      Version.parse("abc")
    }
  }

  @Test
  fun `version toString formatting`() {
    assertEquals("0.0.0", Version(0, 0, 0).toString())
    assertEquals("1.2.3", Version(1, 2, 3).toString())
    assertEquals("10.20.30", Version(10, 20, 30).toString())
  }

  @Test
  fun `version comparison`() {
    val v1 = Version(1, 0, 0)
    val v2 = Version(1, 2, 0)
    val v3 = Version(1, 2, 3)
    val v4 = Version(2, 0, 0)

    assertTrue(v1 < v2)
    assertTrue(v2 < v3)
    assertTrue(v3 < v4)
    assertTrue(v1 < v4)

    assertEquals(0, v1.compareTo(Version(1, 0, 0)))
    assertTrue(v3 > v1)
  }

  @Test
  fun `range with wildcard in open-ended notation`() {
    val range1 = VersionRange.of("1.2.*..")
    assertEquals(Version(1, 2, 0), range1.min)
    assertEquals(Version(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), range1.max)

    val range2 = VersionRange.of("..1.2.*")
    assertEquals(Version(0, 0, 0), range2.min)
    assertEquals(Version(1, 2, Int.MAX_VALUE), range2.max)
  }

  @Test
  fun `complex realistic scenarios`() {
    // Scenario 1: Accept all 1.x versions
    val range1 = VersionRange.of("1.*")
    assertTrue(range1.contains(Version.parse("1.0.0")))
    assertTrue(range1.contains(Version.parse("1.99.999")))
    assertFalse(range1.contains(Version.parse("2.0.0")))
    assertFalse(range1.contains(Version.parse("0.9.9")))

    // Scenario 2: Accept versions from 1.2.x to 1.5.x
    val range2 = VersionRange.of("1.2.*..1.5.*")
    assertTrue(range2.contains(Version.parse("1.2.0")))
    assertTrue(range2.contains(Version.parse("1.3.5")))
    assertTrue(range2.contains(Version.parse("1.5.999")))
    assertFalse(range2.contains(Version.parse("1.1.9")))
    assertFalse(range2.contains(Version.parse("1.6.0")))

    // Scenario 3: Accept everything up to 2.0.0 (common for major version compatibility)
    val range3 = VersionRange.of("..1.99999.99999")  // or we could support ..2.0.0 exclusive
    assertTrue(range3.contains(Version.parse("0.0.1")))
    assertTrue(range3.contains(Version.parse("1.0.0")))
    assertTrue(range3.contains(Version.parse("1.99.0")))
    assertFalse(range3.contains(Version.parse("2.0.0")))
  }
}
