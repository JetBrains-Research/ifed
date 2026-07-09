package org.jetbrains.ifed.common.metrics

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.FileDescriptorMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.binder.system.UptimeMetrics
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration

// Two registries: Temporal's meter tag-keys clash with app meters on a shared registry; disjoint name prefixes keep concatenated scrapes valid.
object AppMetrics {
  private val STANDARD_HTTP_METHODS =
    setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE", "CONNECT")
  private const val KTOR_REQUESTS_METER = "ktor.http.server.requests"
  internal const val MAX_METHOD_TAG_VALUES = 12

  lateinit var appRegistry: PrometheusMeterRegistry
    private set
  lateinit var temporalRegistry: PrometheusMeterRegistry
    private set

  @Synchronized
  fun init(service: String) {
    if (::appRegistry.isInitialized) return

    appRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    temporalRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

    appRegistry.config().commonTags("service", service)
    temporalRegistry.config().commonTags("service", service)

    appRegistry.config().meterFilter(MeterFilter.deny { id ->
      val route = id.getTag("route") ?: id.getTag("uri")
      route == "/metrics" || route == "/"
    })
    // map filters run before accept, so the cap below counts the normalized verb, bounding the attacker-controlled method label.
    appRegistry.config().meterFilter(normalizeHttpMethod())
    appRegistry.config().meterFilter(
      MeterFilter.maximumAllowableTags(KTOR_REQUESTS_METER, "method", MAX_METHOD_TAG_VALUES, MeterFilter.deny())
    )
    // Duration-aware helpers convert to nanos and apply only to Timers (raw doubles would be read as nanos).
    appRegistry.config().meterFilter(MeterFilter.minExpected(KTOR_REQUESTS_METER, Duration.ofMillis(1)))
    appRegistry.config().meterFilter(MeterFilter.maxExpected(KTOR_REQUESTS_METER, Duration.ofSeconds(120)))
    // Publish le buckets for the ktor timer so histogram_quantile (p95 by route) has data; min/max above bound them.
    appRegistry.config().meterFilter(object : MeterFilter {
      override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
        if (id.name == KTOR_REQUESTS_METER)
          DistributionStatisticConfig.builder().percentilesHistogram(true).build().merge(config)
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
      AppMetrics::class.java.getResource("/ifed-build-version.txt")?.readText()?.trim()?.ifBlank { null }
    }.getOrNull() ?: "unknown"
    Gauge.builder("ifed_build_info") { 1.0 }
      .tag("version", version)
      .register(appRegistry)
  }

  fun scrapeAll(): String = appRegistry.scrape() + temporalRegistry.scrape()

  private fun normalizeHttpMethod(): MeterFilter = object : MeterFilter {
    override fun map(id: Meter.Id): Meter.Id {
      if (id.name != KTOR_REQUESTS_METER) return id
      val method = id.getTag("method") ?: return id
      return if (method in STANDARD_HTTP_METHODS) id else id.withTag(Tag.of("method", "OTHER"))
    }
  }
}
