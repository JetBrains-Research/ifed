package org.jetbrains.ifed.common.telemetry

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.FileDescriptorMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.binder.system.UptimeMetrics
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.config.MeterFilterReply
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Duration

// One instance per process; two registries because Temporal's meter tag-keys clash with app meters on a shared registry.
class AppTelemetry(service: String) {
  val appRegistry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  val temporalRegistry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

  init {
    appRegistry.config().commonTags("service", service)
    temporalRegistry.config().commonTags("service", service)

    appRegistry.config().meterFilter(MeterFilter.deny { id ->
      val route = id.getTag("route") ?: id.getTag("uri")
      route == "/metrics" || route == "/"
    })
    // Deny (not map) so a method-token flood can't grow Micrometer's raw-id-keyed preFilterIdToMeterMap.
    appRegistry.config().meterFilter(object : MeterFilter {
      override fun accept(id: Meter.Id): MeterFilterReply =
        if (id.name == KTOR_REQUESTS_METER && id.getTag("method")?.let { it !in STANDARD_HTTP_METHODS } == true)
          MeterFilterReply.DENY else MeterFilterReply.NEUTRAL
    })
    // Bounded SLO buckets keep p95 (histogram_quantile) working without unbounded bucket cardinality.
    appRegistry.config().meterFilter(object : MeterFilter {
      override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
        if (id.name == KTOR_REQUESTS_METER)
          DistributionStatisticConfig.builder().serviceLevelObjectives(*KTOR_SLO_NANOS).build().merge(config)
        else config
    })
    temporalRegistry.config().meterFilter(MeterFilter.minExpected("temporal", Duration.ofMillis(1)))
    temporalRegistry.config().meterFilter(MeterFilter.maxExpected("temporal", Duration.ofSeconds(600)))

    JvmMemoryMetrics().bindTo(appRegistry)
    JvmGcMetrics().bindTo(appRegistry)
    JvmThreadMetrics().bindTo(appRegistry)
    ClassLoaderMetrics().bindTo(appRegistry)
    ProcessorMetrics().bindTo(appRegistry)
    FileDescriptorMetrics().bindTo(appRegistry)
    UptimeMetrics().bindTo(appRegistry)

    // Baked into the jar by generateVersionInfo; falls back to "unknown" when absent (e.g. tests off the classes dir).
    val version = runCatching {
      AppTelemetry::class.java.getResource("/ifed-build-version.txt")?.readText()?.trim()?.ifBlank { null }
    }.getOrNull() ?: "unknown"
    Gauge.builder("ifed_build_info") { 1.0 }
      .tag("version", version)
      .register(appRegistry)
  }

  fun scrapeInto(out: OutputStream) {
    appRegistry.scrape(out)
    temporalRegistry.scrape(out)
  }

  fun scrapeAll(): String = ByteArrayOutputStream().also { scrapeInto(it) }.toString(Charsets.UTF_8)

  companion object {
    private val STANDARD_HTTP_METHODS =
      setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE", "CONNECT")
    private const val KTOR_REQUESTS_METER = "ktor.http.server.requests"

    // SLO values are in nanos (Timer base unit).
    private val KTOR_SLO_NANOS =
      listOf(5L, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000)
        .map { Duration.ofMillis(it).toNanos().toDouble() }
        .toDoubleArray()
  }
}
