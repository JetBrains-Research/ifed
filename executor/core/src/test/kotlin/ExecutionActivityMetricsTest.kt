import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.FinalizeEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.jetbrains.ifed.engine.api.server.ServerEngine
import org.jetbrains.ifed.engine.api.server.ServerEngineFactory
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
import org.jetbrains.ifed.executor.api.AggregationArgs
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

// Writes raw text to metricsPath after delegating; lets tests inject arbitrary file content.
private class RawTextWritingEngineFactory(
  private val delegate: ServerEngineFactory,
  private val text: String,
) : ServerEngineFactory {
  override suspend fun start() = delegate.start()
  override fun close() = delegate.close()
  override fun create(type: ExecutionEngineType): ServerEngine {
    val inner = delegate.create(type)
    return object : ServerEngine by inner {
      override suspend fun aggregate(ctx: AggregateEngineContext) {
        inner.aggregate(ctx)
        java.io.File(ctx.metricsPath).writeText(text)
      }
    }
  }
}

// Delegates to the real factory but intercepts metrics file writes.
private class MetricsWritingEngineFactory(
  private val delegate: ServerEngineFactory,
  private val metricsToWrite: Map<String, Double>?,
) : ServerEngineFactory {
  override suspend fun start() = delegate.start()
  override fun close() = delegate.close()
  override fun create(type: ExecutionEngineType): ServerEngine {
    val inner = delegate.create(type)
    return object : ServerEngine by inner {
      override suspend fun aggregate(ctx: AggregateEngineContext) {
        inner.aggregate(ctx)
        if (metricsToWrite != null) {
          val mapper = jacksonObjectMapper()
          mapper.writeValue(java.io.File(ctx.metricsPath), metricsToWrite)
        }
      }
      override suspend fun prepare(ctx: PrepareEngineContext) {
        inner.prepare(ctx)
        if (metricsToWrite != null) {
          val mapper = jacksonObjectMapper()
          mapper.writeValue(java.io.File(ctx.metricsPath), metricsToWrite)
        }
      }
      override suspend fun finalize(ctx: FinalizeEngineContext) {
        inner.finalize(ctx)
        if (metricsToWrite != null) {
          val mapper = jacksonObjectMapper()
          mapper.writeValue(java.io.File(ctx.metricsPath), metricsToWrite)
        }
      }
    }
  }
}

class ExecutionActivityMetricsTest {
  @TempDir
  lateinit var tmpDir: Path

  lateinit var storageSpec: ArtifactStorageSpec.Fs
  lateinit var storage: ArtifactStorage

  private val baseFactory = InprocServerEngineFactory(InprocServerEngineConfig())

  @BeforeEach
  fun setUp() {
    storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir)
    storage = createArtifactStorage(storageSpec)
  }

  private fun aggregateActivity(metrics: Map<String, Double>?) =
    ExecutionActivityImpl(MetricsWritingEngineFactory(baseFactory, metrics), tmpDir)

  private suspend fun aggregateArgs(): AggregationArgs {
    val plan = """
      data class AgentState(val value: Int)
      data class AggregatedState(val sum: Int)
      fun aggregate(states: Sequence<AgentState>) = AggregatedState(states.sumOf { it.value })
    """
    return AggregationArgs(
      taskId = "",
      iterationNumber = 0,
      plan = storage.write("plan.jar", compile(plan, tmpDir.toFile()).toFile().inputStream()),
      agentStates = ArtifactGroupReference(
        dir = "",
        refs = listOf(
          storage.write("agent1.bin", TestAgentState(1).toProto().toByteArray().inputStream()),
        )
      ),
      aggrState = "aggr_metrics.bin",
      engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
      storage = storageSpec,
    )
  }

  // ── aggregate metrics file is present ─────────────────────────────────────

  @Test
  fun `aggregate result metrics populated when engine writes metrics file`() = runTest {
    val activity = aggregateActivity(mapOf("loss" to 0.5, "acc" to 0.9))
    val result = activity.aggregate(aggregateArgs())
    assert(result.metrics["loss"] == 0.5) { "Expected loss=0.5, got ${result.metrics}" }
    assert(result.metrics["acc"] == 0.9) { "Expected acc=0.9, got ${result.metrics}" }
  }

  // ── aggregate metrics file absent ─────────────────────────────────────────

  @Test
  fun `aggregate result metrics empty when engine does not write metrics file`() = runTest {
    val activity = aggregateActivity(null)
    val result = activity.aggregate(aggregateArgs())
    assert(result.metrics.isEmpty()) { "Expected empty metrics, got ${result.metrics}" }
  }

  // ── malformed JSON in metrics file ────────────────────────────────────────

  @Test
  fun `aggregate result metrics empty when metrics file contains malformed JSON`() = runTest {
    // Use a factory that writes broken JSON
    val brokenFactory = object : ServerEngineFactory {
      override suspend fun start() {}
      override fun close() {}
      override fun create(type: ExecutionEngineType): ServerEngine {
        val inner = baseFactory.create(type)
        return object : ServerEngine by inner {
          override suspend fun aggregate(ctx: AggregateEngineContext) {
            inner.aggregate(ctx)
            java.io.File(ctx.metricsPath).writeText("not valid json {{{{")
          }
        }
      }
    }
    val activity = ExecutionActivityImpl(brokenFactory, tmpDir)
    // must not throw
    val result = activity.aggregate(aggregateArgs())
    assert(result.metrics.isEmpty()) { "Expected empty metrics on parse failure, got ${result.metrics}" }
  }

  // ── oversized metrics file -> emptyMap, no throw ──────────────────────────

  @Test
  fun `aggregate result metrics empty when metrics file exceeds 1 MiB`() = runTest {
    // Build a JSON object whose byte size is just over MAX_METRICS_FILE_BYTES (1 MiB).
    val padding = "x".repeat(200)
    val entries = (1..6000).joinToString(",") { i -> "\"key$i$padding\": $i.0" }
    val oversizedJson = "{$entries}"
    assertTrue(oversizedJson.toByteArray().size > 1_048_576) { "Pre-condition: JSON must exceed 1 MiB" }
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, oversizedJson), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertTrue(result.metrics.isEmpty()) { "Expected emptyMap for oversized file, got ${result.metrics.size} entries" }
  }

  // ── entry cap: > 256 entries -> exactly 256 returned ─────────────────────

  @Test
  fun `aggregate result metrics capped at 256 entries when file has more`() = runTest {
    // 300 distinct valid entries; readMetrics must return exactly 256.
    val entries = (1..300).joinToString(",") { i -> "\"key$i\": $i.0" }
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, "{$entries}"), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(256, result.metrics.size) { "Expected exactly 256 entries, got ${result.metrics.size}" }
  }

  // ── key sanitization: control chars stripped ──────────────────────────────

  @Test
  fun `aggregate result metrics key with ESC char is sanitized`() = runTest {
    // JSON \\u001b inside file text is parsed by Jackson as ESC (0x1B) in the key string.
    val json = "{\"a\\u001bloss\": 0.5}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry after sanitization, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertFalse(key.any { it.code == 0x1b }) { "Sanitized key must not contain ESC (0x1b), got: $key" }
    assertEquals("aloss", key) { "Expected 'aloss' after stripping ESC char, got: $key" }
  }

  @Test
  fun `aggregate result metrics key with newline char is sanitized`() = runTest {
    // JSON \\u000a inside file text is parsed by Jackson as LF (0x0A) in the key string.
    val json = "{\"a\\u000aloss\": 0.5}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry after sanitization, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertFalse(key.contains('\n')) { "Sanitized key must not contain newline (0x0a), got: $key" }
    assertEquals("aloss", key) { "Expected 'aloss' after stripping newline char, got: $key" }
  }

  @Test
  fun `aggregate result metrics key longer than 128 chars is truncated to 128`() = runTest {
    val longKey = "k".repeat(200)
    val json = "{\"$longKey\": 1.0}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry for long key, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertEquals(128, key.length) { "Key must be truncated to 128 chars, got length ${key.length}" }
  }

  // ── non-finite values dropped ─────────────────────────────────────────────

  @Test
  fun `aggregate result metrics drops Infinity value written as overflow JSON number`() = runTest {
    // 1e400 is a syntactically valid JSON number that overflows to Double.POSITIVE_INFINITY.
    val json = "{\"finite\": 1.5, \"inf_val\": 1e400}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertFalse(result.metrics.containsKey("inf_val")) { "Infinity value must be dropped, got ${result.metrics}" }
    assertEquals(1.5, result.metrics["finite"]) { "Finite value must be kept, got ${result.metrics}" }
  }

  @Test
  fun `aggregate result metrics empty and no throw when file contains bare NaN token`() = runTest {
    // Bare NaN is non-standard JSON; Jackson rejects the file entirely -> emptyMap, no throw.
    val json = "{\"finite\": 1.0, \"nan_val\": NaN}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertTrue(result.metrics.isEmpty()) { "Expected emptyMap for bare NaN file, got ${result.metrics}" }
  }

  // ── C1 control chars (U+0080-U+009F) stripped ────────────────────────────

  @Test
  fun `aggregate result metrics key with C1 control char U+009B is stripped`() = runTest {
    // JSON  is 8-bit CSI; METRICS_KEY_STRIP \p{Cc} now covers the C1 range U+0080-U+009F.
    val json = "{\"a\\u009bloss\": 0.5}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry after C1 sanitization, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertFalse(key.any { it.code in 0x80..0x9F }) { "Sanitized key must not contain C1 control chars, got: $key" }
    assertEquals("aloss", key) { "Expected 'aloss' after stripping U+009B, got: $key" }
  }

  // ── Unicode line/paragraph separators (U+2028/U+2029) stripped ───────────

  @Test
  fun `aggregate result metrics key with line and paragraph separators is stripped`() = runTest {
    //   = Line Separator (\p{Zl}),   = Paragraph Separator (\p{Zp}).
    val json = "{\"a\\u2028b\\u2029c\": 0.5}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry after separator sanitization, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertFalse(key.any { it.code == 0x2028 }) { "Sanitized key must not contain U+2028, got: $key" }
    assertFalse(key.any { it.code == 0x2029 }) { "Sanitized key must not contain U+2029, got: $key" }
    assertEquals("abc", key) { "Expected 'abc' after stripping U+2028 and U+2029, got: $key" }
  }

  // ── Unicode format / zero-width chars stripped ────────────────────────────

  @Test
  fun `aggregate result metrics key with zero-width space and bidi override is stripped`() = runTest {
    // ​ = Zero-Width Space (\p{Cf}), ‮ = Right-to-Left Override (\p{Cf}).
    val json = "{\"a\\u200bb\\u202ec\": 0.5}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertEquals(1, result.metrics.size) { "Expected one entry after format-char sanitization, got ${result.metrics}" }
    val key = result.metrics.keys.single()
    assertFalse(key.any { it.code == 0x200B }) { "Sanitized key must not contain U+200B (ZWSP), got: $key" }
    assertFalse(key.any { it.code == 0x202E }) { "Sanitized key must not contain U+202E (RLO), got: $key" }
    assertEquals("abc", key) { "Expected 'abc' after stripping format chars, got: $key" }
  }

  // ── key that sanitizes to empty is skipped ────────────────────────────────

  @Test
  fun `aggregate result metrics skips entry whose key is entirely stripped chars`() = runTest {
    // A key consisting only of \p{Cc}+\p{Cf} chars becomes empty and must be dropped; "ok" survives.
    val json = "{\"\\u009b\\u200b\": 0.5, \"ok\": 1.0}"
    val activity = ExecutionActivityImpl(RawTextWritingEngineFactory(baseFactory, json), tmpDir)
    val result = activity.aggregate(aggregateArgs())
    assertFalse(result.metrics.containsKey("")) { "Empty sanitized key must not appear in result, got ${result.metrics}" }
    assertTrue(result.metrics.containsKey("ok")) { "Valid key 'ok' must be present, got ${result.metrics}" }
    assertEquals(1, result.metrics.size) { "Expected exactly one entry ('ok'), got ${result.metrics}" }
  }
}
