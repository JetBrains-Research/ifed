package org.jetbrains.ifed.meter.core

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.json.JsonReadFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_HISTOGRAM_ELEMENTS
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_KEY_LEN
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.MAX_METRIC_KEYS
import java.nio.file.Path

class MetricsValidationException(message: String) : Exception(message)

data class Envelope(
  val scalars: Map<String, Double>,
  val histograms: Map<String, List<Double>>,
  val histogramEdges: Map<String, List<Double>> = emptyMap(),
)

object ValidatingMetricsParser {
  // allow NaN/Inf tokens so the finiteness check rejects them as MetricsValidationException, not a raw parse error
  private val factory = jacksonObjectMapper().factory
    .configure(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS.mappedFeature(), true)

  fun parse(bundle: Path): Envelope {
    var scalars: Map<String, Double> = emptyMap()
    var histograms: Map<String, List<Double>> = emptyMap()
    var histogramEdges: Map<String, List<Double>> = emptyMap()
    var keyCount = 0
    var elementSum = 0L

    factory.createParser(bundle.toFile()).use { p ->
      try {
        if (p.nextToken() != JsonToken.START_OBJECT) {
          throw MetricsValidationException("metrics bundle must be a JSON object")
        }
        while (p.nextToken() != JsonToken.END_OBJECT) {
          val section = p.currentName()
          p.nextToken()
          when (section) {
            "scalars" -> {
              val parsed = LinkedHashMap<String, Double>()
              forEachEntry(p, "scalars") { key ->
                checkKey(key, ++keyCount)
                parsed[key] = readNumber(p)
              }
              scalars = parsed
            }
            "histograms" -> {
              val parsed = LinkedHashMap<String, List<Double>>()
              forEachEntry(p, "histograms") { key ->
                checkKey(key, ++keyCount)
                val values = ArrayList<Double>()
                if (p.currentToken() != JsonToken.START_ARRAY) {
                  throw MetricsValidationException("histogram value must be an array")
                }
                while (p.nextToken() != JsonToken.END_ARRAY) {
                  elementSum++
                  if (elementSum > MAX_HISTOGRAM_ELEMENTS) {
                    throw MetricsValidationException("histogram elements exceed $MAX_HISTOGRAM_ELEMENTS")
                  }
                  values.add(readNumber(p))
                }
                parsed[key] = values
              }
              histograms = parsed
            }
            "histogram_edges" -> {
              val parsed = LinkedHashMap<String, List<Double>>()
              forEachEntry(p, "histogram_edges") { key ->
                // edges keys are a subset of already-counted histogram keys; validate shape only
                checkKeyShape(key)
                val values = ArrayList<Double>()
                if (p.currentToken() != JsonToken.START_ARRAY) {
                  throw MetricsValidationException("histogram edges value must be an array")
                }
                while (p.nextToken() != JsonToken.END_ARRAY) {
                  elementSum++
                  if (elementSum > MAX_HISTOGRAM_ELEMENTS) {
                    throw MetricsValidationException("histogram elements exceed $MAX_HISTOGRAM_ELEMENTS")
                  }
                  values.add(readNumber(p))
                }
                parsed[key] = values
              }
              histogramEdges = parsed
            }
            else -> p.skipChildren()
          }
        }
        // reject trailing garbage / a smuggled second concatenated object
        if (p.nextToken() != null) throw MetricsValidationException("trailing data after metrics object")
      } catch (e: JacksonException) {
        throw MetricsValidationException("malformed metrics bundle: ${e.originalMessage}")
      }
    }
    // scalars and histograms share one run.log namespace downstream; a collision would silently drop a scalar
    scalars.keys.firstOrNull { it in histograms }?.let {
      throw MetricsValidationException("key '$it' present in both scalars and histograms")
    }
    histogramEdges.forEach { (key, edges) ->
      val counts = histograms[key]
        ?: throw MetricsValidationException("histogram_edges key '$key' has no matching histogram")
      if (edges.size != counts.size + 1) {
        throw MetricsValidationException("histogram_edges['$key'] must have counts+1 entries")
      }
      if (edges.zipWithNext().any { (a, b) -> b <= a }) {
        throw MetricsValidationException("histogram_edges['$key'] must be strictly increasing")
      }
    }
    return Envelope(scalars, histograms, histogramEdges)
  }

  private inline fun forEachEntry(p: JsonParser, section: String, body: (String) -> Unit) {
    if (p.currentToken() != JsonToken.START_OBJECT) {
      throw MetricsValidationException("'$section' must be an object")
    }
    while (p.nextToken() != JsonToken.END_OBJECT) {
      val key = p.currentName()
      p.nextToken()
      body(key)
    }
  }

  private fun readNumber(p: JsonParser): Double {
    if (p.currentToken() != JsonToken.VALUE_NUMBER_FLOAT && p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
      throw MetricsValidationException("metric value is not a number")
    }
    val value = p.doubleValue
    if (!value.isFinite()) throw MetricsValidationException("metric value is not finite")
    return value
  }

  private fun checkKey(key: String, count: Int) {
    checkKeyShape(key)
    if (count > MAX_METRIC_KEYS) throw MetricsValidationException("metric keys exceed $MAX_METRIC_KEYS")
  }

  private fun checkKeyShape(key: String) {
    if (key.length > MAX_KEY_LEN) throw MetricsValidationException("metric key exceeds $MAX_KEY_LEN chars")
    // printable-ASCII allowlist: closes Unicode label-spoofing
    if (key.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in " ._/:@()%+-[]" }) {
      throw MetricsValidationException("metric key contains a disallowed character")
    }
  }
}
