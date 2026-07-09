package org.jetbrains.ifed.common.metrics

import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// AppMetrics is a guarded process-wide singleton; the @BeforeAll init below is this JVM's first (and only real) init call.
class AppMetricsTest {

  companion object {
    private const val SERVICE = "app-metrics-test-service"

    @JvmStatic
    @BeforeAll
    fun initOnce() {
      AppMetrics.init(SERVICE)
    }
  }

  // `# TYPE` lines carry metric family name+type only (no live values) -> a time-stable structural fingerprint.
  private fun typeLines(text: String): Set<String> =
    text.lineSequence().filter { it.startsWith("# TYPE ") }.toSet()

  // Scoped to the ktor family line so an unrelated "method" tag elsewhere could never inflate the count.
  private fun methodTagValues(scrape: String): Set<String> =
    scrape.lineSequence()
      .filter { it.contains("ktor_http_server_requests_seconds") }
      .flatMap { line -> Regex("method=\"([^\"]*)\"").findAll(line).map { it.groupValues[1] } }
      .toSet()

  private fun assertValidPrometheusExposition(text: String) {
    text.lineSequence()
      .filter { it.isNotBlank() && !it.startsWith("#") }
      .forEach { line ->
        val nameEnd = line.indexOfFirst { it == '{' || it == ' ' }
        assertTrue(nameEnd > 0, "metric line must start with a name: $line")
        val name = line.substring(0, nameEnd)
        assertTrue(Regex("^[a-zA-Z_:][a-zA-Z0-9_:]*$").matches(name), "invalid metric name: $name")
        val valueToken = line.trim().split(Regex("\\s+")).last()
        val numeric = valueToken.toDoubleOrNull() != null || valueToken in setOf("NaN", "+Inf", "-Inf")
        assertTrue(numeric, "metric line must end with a numeric value: $line")
      }
  }

  @Test
  fun `init populates appRegistry with deterministic JVM binder metrics`() {
    val scrape = AppMetrics.appRegistry.scrape()

    assertTrue(scrape.contains("jvm_memory_used_bytes"), "JvmMemoryMetrics output missing")
    assertTrue(scrape.contains("jvm_threads_live_threads"), "JvmThreadMetrics output missing")
    assertTrue(scrape.contains("jvm_classes_loaded_classes"), "ClassLoaderMetrics output missing")
    assertTrue(scrape.contains("process_uptime_seconds"), "UptimeMetrics output missing")
  }

  @Test
  fun `service common tag is applied to app metrics`() {
    val scrape = AppMetrics.appRegistry.scrape()
    assertTrue(scrape.contains("service=\"$SERVICE\""), "expected service tag on scraped series")
  }

  @Test
  fun `appRegistry and temporalRegistry are distinct PrometheusMeterRegistry instances`() {
    assertNotSame(AppMetrics.appRegistry, AppMetrics.temporalRegistry)
    assertTrue(AppMetrics.appRegistry is PrometheusMeterRegistry)
    assertTrue(AppMetrics.temporalRegistry is PrometheusMeterRegistry)
  }

  @Test
  fun `scrapeAll concatenates appRegistry and temporalRegistry scrapes`() {
    // Scrape sources before scrapeAll so their (only-growing) family sets are subsets of the later read.
    val appTypeLines = typeLines(AppMetrics.appRegistry.scrape())
    val temporalTypeLines = typeLines(AppMetrics.temporalRegistry.scrape())
    val allTypeLines = typeLines(AppMetrics.scrapeAll())

    assertTrue(allTypeLines.containsAll(appTypeLines), "scrapeAll is missing appRegistry metric families")
    assertTrue(allTypeLines.containsAll(temporalTypeLines), "scrapeAll is missing temporalRegistry metric families")
  }

  @Test
  fun `scrapeAll produces valid Prometheus exposition text`() {
    assertValidPrometheusExposition(AppMetrics.scrapeAll())
  }

  @Test
  fun `empty temporalRegistry scrape carries no metric data and does not break scrapeAll`() {
    val temporalScrape = AppMetrics.temporalRegistry.scrape()

    assertValidPrometheusExposition(temporalScrape)
    assertTrue(
      temporalScrape.lineSequence().all { it.isBlank() || it.startsWith("#") },
      "no meters were ever registered on temporalRegistry, so no data lines are expected",
    )
    val appTypeLines = typeLines(AppMetrics.appRegistry.scrape())
    val allTypeLines = typeLines(AppMetrics.scrapeAll())
    assertTrue(
      allTypeLines.containsAll(appTypeLines),
      "scrapeAll must still concatenate appRegistry families even though temporalRegistry is empty",
    )
  }

  @Test
  fun `repeated init calls are idempotent and do not replace registries or double-register JVM binders`() {
    AppMetrics.init("some-other-service")
    val appRegistryAfterFirst = AppMetrics.appRegistry
    val temporalRegistryAfterFirst = AppMetrics.temporalRegistry
    // Per-binder gauge counts are GC-immune (unlike total meters.size, which grows when JvmGcMetrics lazily registers jvm_gc_pause); a double bindTo would double them.
    val eagerBinders = listOf("jvm.memory.used", "jvm.threads.live", "jvm.classes.loaded", "process.uptime")
    val gaugeCountsAfterFirst = eagerBinders.associateWith { AppMetrics.appRegistry.find(it).gauges().size }

    AppMetrics.init("yet-another-service")

    assertSame(appRegistryAfterFirst, AppMetrics.appRegistry, "appRegistry must not be replaced")
    assertSame(temporalRegistryAfterFirst, AppMetrics.temporalRegistry, "temporalRegistry must not be replaced")
    val gaugeCountsAfterSecond = eagerBinders.associateWith { AppMetrics.appRegistry.find(it).gauges().size }
    assertEquals(gaugeCountsAfterFirst, gaugeCountsAfterSecond, "JVM binders must not be bound a second time")
  }

  @Test
  fun `meter tagged with route slash-metrics is denied by the self-scrape filter`() {
    val name = "test_self_scrape_denied_by_route"
    Timer.builder(name).tag("route", "/metrics").register(AppMetrics.appRegistry)

    assertNull(AppMetrics.appRegistry.find(name).timer())
    assertFalse(AppMetrics.appRegistry.scrape().contains(name))
  }

  @Test
  fun `meter tagged with uri root path is denied by the self-scrape filter`() {
    val name = "test_self_scrape_denied_by_uri"
    Timer.builder(name).tag("uri", "/").register(AppMetrics.appRegistry)

    assertNull(AppMetrics.appRegistry.find(name).timer())
  }

  @Test
  fun `meter tagged with a non-self-scrape route is not denied`() {
    val name = "test_self_scrape_allowed"
    Timer.builder(name).tag("route", "/driver/v1/tasks").register(AppMetrics.appRegistry)

    assertNotNull(AppMetrics.appRegistry.find(name).timer())
  }

  @Test
  fun `non-standard http method tag is normalized to OTHER in the scrape output`() {
    Timer.builder("ktor.http.server.requests").tag("method", "PROPFIND").register(AppMetrics.appRegistry)
    val scrape = AppMetrics.appRegistry.scrape()

    assertFalse(scrape.contains("method=\"PROPFIND\""), "raw non-standard verb must not appear as a method value")
    assertTrue(scrape.contains("method=\"OTHER\""), "non-standard verb must collapse to the OTHER method value")
  }

  @Test
  fun `standard http method tag GET is preserved as-is in the scrape output`() {
    Timer.builder("ktor.http.server.requests").tag("method", "GET").register(AppMetrics.appRegistry)
    val scrape = AppMetrics.appRegistry.scrape()

    assertTrue(scrape.contains("method=\"GET\""), "standard verb must be preserved unchanged")
  }

  @Test
  fun `flooding many distinct non-standard http methods does not create new method series beyond OTHER`() {
    val floodedVerbs = (1..50).map { "FLOOD_VERB_$it" }
    floodedVerbs.forEach { verb ->
      Timer.builder("ktor.http.server.requests").tag("method", verb).register(AppMetrics.appRegistry)
    }
    val methodValues = methodTagValues(AppMetrics.appRegistry.scrape())

    assertTrue(floodedVerbs.none { it in methodValues }, "flooded raw verbs must never surface as method values")
    assertTrue(methodValues.contains("OTHER"), "flooded verbs must collapse into the OTHER method value")
    assertTrue(methodValues.size <= AppMetrics.MAX_METHOD_TAG_VALUES, "method tag cardinality must stay within the configured cap")
  }
}
