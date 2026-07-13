package org.jetbrains.ifed.common.telemetry

import io.micrometer.core.instrument.Timer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

// AppTelemetry is a per-process class now; each test builds a fresh instance, so there is no shared/global state to reset.
class AppTelemetryTest {

  private val ktorMeter = "ktor.http.server.requests"

  // `# TYPE` lines carry metric family name+type only (no live values) -> a time-stable structural fingerprint.
  private fun typeLines(text: String): Set<String> =
    text.lineSequence().filter { it.startsWith("# TYPE ") }.toSet()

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
  fun `constructor populates appRegistry with deterministic JVM binder metrics`() {
    val scrape = AppTelemetry("jvm-binder-test").appRegistry.scrape()

    assertTrue(scrape.contains("jvm_memory_used_bytes"), "JvmMemoryMetrics output missing")
    assertTrue(scrape.contains("jvm_threads_live_threads"), "JvmThreadMetrics output missing")
    assertTrue(scrape.contains("jvm_classes_loaded_classes"), "ClassLoaderMetrics output missing")
    assertTrue(scrape.contains("process_uptime_seconds"), "UptimeMetrics output missing")
  }

  @Test
  fun `service common tag is applied to app metrics`() {
    val service = "app-metrics-test-service"
    val scrape = AppTelemetry(service).appRegistry.scrape()
    assertTrue(scrape.contains("service=\"$service\""), "expected service tag on scraped series")
  }

  @Test
  fun `co-located instances keep distinct service tags`() {
    val a = AppTelemetry("svc-a").appRegistry.scrape()
    val b = AppTelemetry("svc-b").appRegistry.scrape()

    assertTrue(a.contains("service=\"svc-a\"") && !a.contains("service=\"svc-b\""))
    assertTrue(b.contains("service=\"svc-b\"") && !b.contains("service=\"svc-a\""))
  }

  @Test
  fun `appRegistry and temporalRegistry are distinct registries`() {
    val m = AppTelemetry("distinct-registries-test")
    assertNotSame(m.appRegistry, m.temporalRegistry)
  }

  @Test
  fun `scrapeAll concatenates appRegistry and temporalRegistry scrapes`() {
    val m = AppTelemetry("scrape-all-test")
    // Scrape sources before scrapeAll so their (only-growing) family sets are subsets of the later read.
    val appTypeLines = typeLines(m.appRegistry.scrape())
    val temporalTypeLines = typeLines(m.temporalRegistry.scrape())
    val allTypeLines = typeLines(m.scrapeAll())

    assertTrue(allTypeLines.containsAll(appTypeLines), "scrapeAll is missing appRegistry metric families")
    assertTrue(allTypeLines.containsAll(temporalTypeLines), "scrapeAll is missing temporalRegistry metric families")
  }

  @Test
  fun `scrapeAll produces valid Prometheus exposition text`() {
    assertValidPrometheusExposition(AppTelemetry("exposition-test").scrapeAll())
  }

  @Test
  fun `empty temporalRegistry scrape carries no metric data and does not break scrapeAll`() {
    val m = AppTelemetry("empty-temporal-test")
    val temporalScrape = m.temporalRegistry.scrape()

    assertValidPrometheusExposition(temporalScrape)
    assertTrue(
      temporalScrape.lineSequence().all { it.isBlank() || it.startsWith("#") },
      "no meters were ever registered on temporalRegistry, so no data lines are expected",
    )
    val appTypeLines = typeLines(m.appRegistry.scrape())
    val allTypeLines = typeLines(m.scrapeAll())
    assertTrue(
      allTypeLines.containsAll(appTypeLines),
      "scrapeAll must still concatenate appRegistry families even though temporalRegistry is empty",
    )
  }

  @Test
  fun `meter tagged with route slash-metrics is denied by the self-scrape filter`() {
    val m = AppTelemetry("self-scrape-route-test")
    val name = "test_self_scrape_denied_by_route"
    Timer.builder(name).tag("route", "/metrics").register(m.appRegistry)

    assertNull(m.appRegistry.find(name).timer())
    assertFalse(m.appRegistry.scrape().contains(name))
  }

  @Test
  fun `meter tagged with uri root path is denied by the self-scrape filter`() {
    val m = AppTelemetry("self-scrape-uri-test")
    val name = "test_self_scrape_denied_by_uri"
    Timer.builder(name).tag("uri", "/").register(m.appRegistry)

    assertNull(m.appRegistry.find(name).timer())
  }

  @Test
  fun `meter tagged with a non-self-scrape route is not denied`() {
    val m = AppTelemetry("self-scrape-allowed-test")
    val name = "test_self_scrape_allowed"
    Timer.builder(name).tag("route", "/driver/v1/tasks").register(m.appRegistry)

    assertNotNull(m.appRegistry.find(name).timer())
  }

  @Test
  fun `non-standard http method tag is denied and never registered`() {
    val m = AppTelemetry("method-deny-test")
    Timer.builder(ktorMeter).tag("method", "PROPFIND").register(m.appRegistry)

    assertNull(m.appRegistry.find(ktorMeter).timer(), "non-standard verb meter must not be registered")
    assertFalse(m.appRegistry.scrape().contains("method=\"PROPFIND\""), "denied verb must not appear in scrape")
  }

  @Test
  fun `standard http method tag GET is registered`() {
    val m = AppTelemetry("method-get-test")
    Timer.builder(ktorMeter).tag("method", "GET").register(m.appRegistry)

    assertNotNull(m.appRegistry.find(ktorMeter).timer(), "standard verb meter must be registered")
    assertTrue(m.appRegistry.scrape().contains("method=\"GET\""), "standard verb must be present")
  }

  @Test
  fun `flooding many distinct non-standard http methods registers none of them`() {
    val m = AppTelemetry("method-flood-test")
    (1..50).forEach { i ->
      Timer.builder(ktorMeter).tag("method", "FLOOD_VERB_$i").register(m.appRegistry)
    }

    assertEquals(
      0,
      m.appRegistry.meters.count { it.id.name == ktorMeter },
      "denied non-standard verbs must not accumulate as meters",
    )
  }
}
