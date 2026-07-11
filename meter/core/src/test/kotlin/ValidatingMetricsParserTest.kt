package org.jetbrains.ifed.meter.core

import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_HISTOGRAM_ELEMENTS
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_KEY_LEN
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_METRIC_KEYS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.Writer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.bufferedWriter

class ValidatingMetricsParserTest {
  @TempDir
  lateinit var tmp: Path

  private fun bundle(json: String): Path {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    Files.writeString(f, json)
    return f
  }

  // writes JSON with the given raw key bytes so we can inject arbitrary byte sequences
  private fun bundleWithRawKeyBytes(keyBytes: ByteArray): Path {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    val prefix = "{\"scalars\":{\"".toByteArray(StandardCharsets.UTF_8)
    val suffix = "\":1.0},\"histograms\":{}}".toByteArray(StandardCharsets.UTF_8)
    Files.write(f, prefix + keyBytes + suffix)
    return f
  }

  private fun histogramBundleWithRawKeyBytes(keyBytes: ByteArray): Path {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    val prefix = "{\"scalars\":{},\"histograms\":{\"".toByteArray(StandardCharsets.UTF_8)
    val suffix = "\":[1.0]}}".toByteArray(StandardCharsets.UTF_8)
    Files.write(f, prefix + keyBytes + suffix)
    return f
  }

  @Test
  fun parsesValidBundle() {
    val f = bundle("""{"scalars":{"loss":0.5,"acc":0.9},"histograms":{"grad":[1.0,2.0,3.0]}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(mapOf("loss" to 0.5, "acc" to 0.9), env.scalars)
    assertEquals(listOf(1.0, 2.0, 3.0), env.histograms["grad"])
  }

  @Test
  fun ignoresUnknownSections() {
    val f = bundle("""{"schema":"v1","scalars":{"loss":0.5},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(mapOf("loss" to 0.5), env.scalars)
    assertTrue(env.histograms.isEmpty())
  }

  @Test
  fun rejectsTooManyKeys() {
    val f = writeScalars(tmp, MAX_METRIC_KEYS + 1)
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun acceptsExactKeyCount() {
    val f = writeScalars(tmp, MAX_METRIC_KEYS)
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(MAX_METRIC_KEYS, env.scalars.size)
  }

  @Test
  fun rejectsOverlongKey() {
    val key = "k".repeat(MAX_KEY_LEN + 1)
    val f = bundle("""{"scalars":{"$key":1.0},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun acceptsExactKeyLength() {
    val key = "k".repeat(MAX_KEY_LEN)
    val f = bundle("""{"scalars":{"$key":1.0},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey(key))
  }

  @Test
  fun tripsOnGlobalHistogramSumMidParse() {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    f.bufferedWriter().use { w ->
      w.write("""{"scalars":{},"histograms":{""")
      for (i in 0 until MAX_METRIC_KEYS - 1) {
        if (i > 0) w.write(",")
        w.write(""""h$i":[1.0]""")
      }
      w.write(""","huge":[""")
      writeArray(w, MAX_HISTOGRAM_ELEMENTS)
      w.write("]}}")
    }
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNonNumericScalarValue() {
    val f = bundle("""{"scalars":{"loss":"high"},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsObjectScalarValue() {
    val f = bundle("""{"scalars":{"loss":{"x":1.0}},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsArrayScalarValue() {
    val f = bundle("""{"scalars":{"loss":[1.0]},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNestedArrayHistogramElement() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":[[1.0]]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsObjectHistogramElement() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":[{"x":1.0}]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNonArrayHistogramValue() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":1.0}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNonObjectScalarsSection() {
    val f = bundle("""{"scalars":[1.0],"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNonObjectHistogramsSection() {
    val f = bundle("""{"scalars":{},"histograms":[1.0]}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsTopLevelArray() {
    val f = bundle("""[{"scalars":{}}]""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsNaNScalarValue() {
    val f = bundle("""{"scalars":{"loss":NaN},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsInfinityScalarValue() {
    val f = bundle("""{"scalars":{"loss":Infinity},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsSyntacticallyMalformedBundle() {
    val f = bundle("""{"scalars":{"a":1.0}}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsSingleQuotedKeys() {
    val f = bundle("""{'scalars':{'a':1.0}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsTrailingSecondObject() {
    val f = bundle("""{"scalars":{}}{"scalars":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun rejectsTrailingGarbage() {
    val f = bundle("""{"scalars":{}} garbage""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun acceptsExactHistogramElementSum() {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    f.bufferedWriter().use { w ->
      w.write("""{"scalars":{},"histograms":{"h":[""")
      writeArray(w, MAX_HISTOGRAM_ELEMENTS)
      w.write("]}}")
    }
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(MAX_HISTOGRAM_ELEMENTS, env.histograms.getValue("h").size.toLong())
  }

  // --- checkKey: metric-key printable-ASCII allowlist ---

  @Test
  fun scalarKeyWithC0ControlCharIsRejected() {
    // 0x01 is a C0 control char; Jackson rejects raw control bytes in JSON strings
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte(), 0x01, 'b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithDelIsRejected() {
    // 0x7F DEL; Jackson ALLOW_NON_NUMERIC_NUMBERS doesn't exempt DEL from key validation
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte(), 0x7F.toByte(), 'b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithC1ControlIsRejected() {
    // 0x80 encoded as UTF-8 two-byte sequence (0xC2 0x80) = U+0080 (first C1 control)
    val c1Bytes = byteArrayOf(0xC2.toByte(), 0x80.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + c1Bytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithLoneSurrogateIsRejected() {
    // write JSON escape \uD800 as ASCII bytes so Jackson decodes it as a lone surrogate char
    val f = bundleWithRawKeyBytes(
      "a\\uD800b".toByteArray(StandardCharsets.US_ASCII)
    )
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithBidiCharIsRejected() {
    // U+202E RIGHT-TO-LEFT OVERRIDE encoded as UTF-8 (E2 80 AE)
    val bidiBytes = byteArrayOf(0xE2.toByte(), 0x80.toByte(), 0xAE.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + bidiBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithZeroWidthCharIsRejected() {
    // U+200B ZERO WIDTH SPACE encoded as UTF-8 (E2 80 8B)
    val zwsBytes = byteArrayOf(0xE2.toByte(), 0x80.toByte(), 0x8B.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + zwsBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithBomIsRejected() {
    // U+FEFF BOM encoded as UTF-8 (EF BB BF)
    val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + bomBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithBidiIsolateIsRejected() {
    // U+2066 LEFT-TO-RIGHT ISOLATE encoded as UTF-8 (E2 81 A6)
    val isolateBytes = byteArrayOf(0xE2.toByte(), 0x81.toByte(), 0xA6.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + isolateBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithWordJoinerIsRejected() {
    // U+2060 WORD JOINER encoded as UTF-8 (E2 81 A0)
    val wjBytes = byteArrayOf(0xE2.toByte(), 0x81.toByte(), 0xA0.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + wjBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithArabicLetterMarkIsRejected() {
    // U+061C ARABIC LETTER MARK encoded as UTF-8 (D8 9C)
    val almBytes = byteArrayOf(0xD8.toByte(), 0x9C.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + almBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithNoBreakSpaceIsRejected() {
    // U+00A0 NO-BREAK SPACE (SPACE_SEPARATOR) encoded as UTF-8 (C2 A0)
    val nbspBytes = byteArrayOf(0xC2.toByte(), 0xA0.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + nbspBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithSoftHyphenIsRejected() {
    // U+00AD SOFT HYPHEN (FORMAT) encoded as UTF-8 (C2 AD)
    val shyBytes = byteArrayOf(0xC2.toByte(), 0xAD.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + shyBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithHangulFillerIsRejected() {
    // U+3164 HANGUL FILLER (Lo, renders blank) encoded as UTF-8 (E3 85 A4)
    val fillerBytes = byteArrayOf(0xE3.toByte(), 0x85.toByte(), 0xA4.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + fillerBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithCombiningMarkIsRejected() {
    // U+0301 COMBINING ACUTE ACCENT (Mn) encoded as UTF-8 (CC 81)
    val markBytes = byteArrayOf(0xCC.toByte(), 0x81.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + markBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithBrailleBlankIsRejected() {
    // U+2800 BRAILLE PATTERN BLANK (So, renders as an empty cell) encoded as UTF-8 (E2 A0 80)
    val brailleBytes = byteArrayOf(0xE2.toByte(), 0xA0.toByte(), 0x80.toByte())
    val f = bundleWithRawKeyBytes(byteArrayOf('a'.code.toByte()) + brailleBytes + byteArrayOf('b'.code.toByte()))
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarKeyWithCocoBracketRangeIsAccepted() {
    // brackets are in the allowlist: COCO-style mAP@[0.5:0.95]
    val f = bundle("""{"scalars":{"mAP@[0.5:0.95]":0.42},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("mAP@[0.5:0.95]"))
  }

  @Test
  fun scalarKeyWithEqualsIsRejected() {
    // '=' is outside the allowlist
    val f = bundle("""{"scalars":{"a=b":0.5},"histograms":{}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun histogramKeyWithC0ControlCharIsRejected() {
    // checkKey is also called for histogram section keys
    val f = histogramBundleWithRawKeyBytes(
      byteArrayOf('g'.code.toByte(), 'r'.code.toByte(), 0x02, 'a'.code.toByte(), 'd'.code.toByte())
    )
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun cleanScalarKeyIsAccepted() {
    val f = bundle("""{"scalars":{"loss":0.1},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("loss"))
  }

  @Test
  fun cleanScalarKeyWithAllowedPunctuationIsAccepted() {
    // dots, hyphens, underscores and digits are all safe
    val f = bundle("""{"scalars":{"acc_1.2-b":0.9},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("acc_1.2-b"))
  }

  @Test
  fun scalarKeyWithRegularSpaceIsAccepted() {
    // a plain 0x20 space is a normal separator, not an invisible/control char
    val f = bundle("""{"scalars":{"train loss":0.1},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("train loss"))
  }

  @Test
  fun scalarKeyWithAllowlistedSpecialsIsAccepted() {
    val f = bundle("""{"scalars":{"val/acc@5 (top-1)":0.9},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("val/acc@5 (top-1)"))
  }

  @Test
  fun scalarKeyWithPercentAndPlusIsAccepted() {
    val f = bundle("""{"scalars":{"lr+50%":0.1},"histograms":{}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertTrue(env.scalars.containsKey("lr+50%"))
  }

  // --- histogram_edges parsing ---

  @Test
  fun histogramEdgesSectionParsedIntoEnvelopeField() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0,3.0]},"histogram_edges":{"grad":[0.0,1.0,2.0,3.0]}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(listOf(0.0, 1.0, 2.0, 3.0), env.histogramEdges["grad"])
  }

  @Test
  fun histogramEdgesLengthMismatchRejects() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0,3.0]},"histogram_edges":{"grad":[0.0,1.0,2.0]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun histogramEdgesKeyWithNoMatchingHistogramRejects() {
    val f = bundle("""{"scalars":{},"histograms":{},"histogram_edges":{"ghost":[0.0,1.0]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun scalarAndHistogramKeyCollisionRejects() {
    val f = bundle("""{"scalars":{"loss":0.5},"histograms":{"loss":[1.0,2.0]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun histogramsWithoutEdgesSectionParsesSuccessfully() {
    val f = bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0,3.0]}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(listOf(1.0, 2.0, 3.0), env.histograms["grad"])
    assertTrue(env.histogramEdges.isEmpty())
  }

  @Test
  fun validHistogramEdgesExactlyCountsPlusOneParsesSuccessfully() {
    val f = bundle("""{"scalars":{},"histograms":{"w":[10.0,20.0]},"histogram_edges":{"w":[0.0,0.5,1.0]}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(listOf(0.0, 0.5, 1.0), env.histogramEdges["w"])
    assertEquals(listOf(10.0, 20.0), env.histograms["w"])
  }

  // --- histogram_edges monotonicity ---

  @Test
  fun descendingEdgesRejects() {
    val f = bundle("""{"scalars":{},"histograms":{"h":[1.0,2.0]},"histogram_edges":{"h":[1.0,0.5,0.0]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun duplicateEdgeValueRejects() {
    val f = bundle("""{"scalars":{},"histograms":{"h":[1.0,2.0]},"histogram_edges":{"h":[0.0,0.5,0.5]}}""")
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  @Test
  fun strictlyIncreasingEdgesAccepted() {
    val f = bundle("""{"scalars":{},"histograms":{"h":[1.0,2.0]},"histogram_edges":{"h":[0.0,0.5,1.0]}}""")
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(listOf(0.0, 0.5, 1.0), env.histogramEdges["h"])
  }

  // --- edges keys don't double-count toward MAX_METRIC_KEYS ---

  @Test
  fun bundleAtKeyCapWithEdgesDoesNotTrip() {
    // N histogram keys + their N edges keys must only count as N against the cap
    val f = writeHistogramsWithEdges(tmp, MAX_METRIC_KEYS)
    val env = ValidatingMetricsParser.parse(f)
    assertEquals(MAX_METRIC_KEYS, env.histograms.size)
    assertEquals(MAX_METRIC_KEYS, env.histogramEdges.size)
  }

  @Test
  fun bundleOneOverKeyCapWithHistogramsOnlyTrips() {
    // N+1 histogram keys (no edges) must trip the cap
    val f = writeHistogramsOnly(tmp, MAX_METRIC_KEYS + 1)
    assertThrows<MetricsValidationException> { ValidatingMetricsParser.parse(f) }
  }

  private fun writeScalars(dir: Path, count: Int): Path {
    val f = Files.createTempFile(dir, "bundle-", ".json")
    f.bufferedWriter().use { w ->
      w.write("""{"scalars":{""")
      for (i in 0 until count) {
        if (i > 0) w.write(",")
        w.write(""""s$i":$i.0""")
      }
      w.write("""},"histograms":{}}""")
    }
    return f
  }

  private fun writeHistogramsOnly(dir: Path, count: Int): Path {
    val f = Files.createTempFile(dir, "bundle-", ".json")
    f.bufferedWriter().use { w ->
      w.write("""{"scalars":{},"histograms":{""")
      for (i in 0 until count) {
        if (i > 0) w.write(",")
        w.write(""""h$i":[1.0]""")
      }
      w.write("}}")
    }
    return f
  }

  private fun writeHistogramsWithEdges(dir: Path, count: Int): Path {
    val f = Files.createTempFile(dir, "bundle-", ".json")
    f.bufferedWriter().use { w ->
      w.write("""{"scalars":{},"histograms":{""")
      for (i in 0 until count) {
        if (i > 0) w.write(",")
        w.write(""""h$i":[1.0]""")
      }
      w.write("""},"histogram_edges":{""")
      for (i in 0 until count) {
        if (i > 0) w.write(",")
        w.write(""""h$i":[0.0,1.0]""")
      }
      w.write("}}")
    }
    return f
  }

  private fun writeArray(w: Writer, count: Long) {
    for (i in 0 until count) {
      if (i > 0) w.write(",")
      w.write("1.0")
    }
  }
}
