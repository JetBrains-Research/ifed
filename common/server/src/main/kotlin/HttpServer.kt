package org.jetbrains.ifed.common.server

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
import io.ktor.server.metrics.micrometer.*
import io.ktor.server.netty.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import org.jetbrains.ifed.common.telemetry.AppTelemetry
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.event.Level
import java.util.*

private val allowHeadersInLog = System.getenv("IFED_ALLOW_HEADERS_IN_LOG")?.toBoolean() ?: false

// Identity headers must never appear in logs even when header logging is enabled.
private fun redactIdentityHeaders(name: String, values: List<String>): String {
  val lower = name.lowercase()
  return if (lower.startsWith("x-auth-request-") || lower == "x-forwarded-user") "[redacted]" else values.toString()
}

private fun ApplicationCall.diagnosticContext(): String {
  val remote = request.local.remoteAddress
  val ct = request.contentType()
  val cl = request.headers["Content-Length"]
  return "remote=$remote, contentType=$ct, contentLength=$cl"
}

// Defense against CRLF injection into log lines via a crafted request URI.
private fun sanitizeForLog(raw: String): String = buildString(raw.length) {
  for (c in raw) {
    when {
      c == '\r' -> append("\\r")
      c == '\n' -> append("\\n")
      c == '\t' -> append("\\t")
      c.code < 0x20 || c.code == 0x7f -> append(String.format("\\x%02x", c.code))
      else -> append(c)
    }
  }
}

private val ApplicationCall.safeUri: String get() = sanitizeForLog(request.uri)

class PayloadTooLargeException(message: String) : RuntimeException(message)

private const val DEFAULT_MAX_BODY_SIZE_BYTES = 1L * 1024 * 1024 // 1 MB

private const val MAX_CAUSE_CHAIN_DEPTH = 32

private fun Throwable.findPayloadTooLarge(): PayloadTooLargeException? {
  val seen = java.util.IdentityHashMap<Throwable, Unit>()
  var current: Throwable? = this
  var depth = 0
  while (current != null && depth < MAX_CAUSE_CHAIN_DEPTH) {
    if (seen.put(current, Unit) != null) return null
    if (current is PayloadTooLargeException) return current
    current = current.cause
    depth++
  }
  return null
}

private suspend fun ApplicationCall.respondPayloadTooLarge(message: String?) {
  application.log.warn("Payload too large: $safeUri: $message (${diagnosticContext()})")
  try {
    respondText(message ?: "Payload too large", status = HttpStatusCode.PayloadTooLarge)
  } catch (_: Exception) {
    // response already committed (e.g. Netty closed the channel after RST)
  }
}

// Start a metrics-only server without leaking Ktor types to callers; for non-Ktor modules such as the agent hive.
fun startTelemetryServer(port: Int, telemetry: AppTelemetry, host: String = "0.0.0.0") {
  createServer(port = port, host = host, telemetry = telemetry).start(wait = false)
}

fun createServer(
  port: Int,
  host: String = "0.0.0.0",
  responseWriteTimeoutSeconds: Int = 120,
  // `0` disables Netty's ReadTimeoutHandler. Setting > 0 closes any connection
  // that receives no bytes for the given window — including a long-poll waiting
  // for a server-side event (the assigner holds requests for up to 600 s).
  // Only opt in for services that do not long-poll.
  requestReadTimeoutSeconds: Int = 0,
  maxBodySizeBytes: Long = DEFAULT_MAX_BODY_SIZE_BYTES,
  telemetry: AppTelemetry? = null,
  routes: Application.() -> Unit = {},
) = embeddedServer(Netty, configure = {
    connectors.add(EngineConnectorBuilder().apply {
      this.port = port
      this.host = host
    })
    this.responseWriteTimeoutSeconds = responseWriteTimeoutSeconds
    this.requestReadTimeoutSeconds = requestReadTimeoutSeconds
  }) {
    intercept(ApplicationCallPipeline.Plugins) {
      val contentLength = call.request.headers["Content-Length"]?.toLongOrNull()
      if (contentLength != null && contentLength > maxBodySizeBytes) {
        call.respond(HttpStatusCode.PayloadTooLarge, "Request body too large (max $maxBodySizeBytes bytes)")
        finish()
        return@intercept
      }
    }

    receivePipeline.intercept(ApplicationReceivePipeline.Before) { value ->
      if (value !is ByteReadChannel) return@intercept
      val app = call.application
      val limited = app.writer(coroutineContext) {
        val buf = ByteArray(8192)
        var total = 0L
        while (!value.isClosedForRead) {
          val n = value.readAvailable(buf, 0, buf.size)
          if (n <= 0) break
          total += n
          if (total > maxBodySizeBytes) {
            throw PayloadTooLargeException("Request body too large (max $maxBodySizeBytes bytes)")
          }
          channel.writeFully(buf, 0, n)
        }
      }.channel
      proceedWith(limited)
    }

    install(ContentNegotiation) {
      register(ContentType.Application.ProtoBuf, ProtobufConverter())
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        enable(SerializationFeature.INDENT_OUTPUT)
        setSerializationInclusion(JsonInclude.Include.NON_NULL)
        // Forward-compat: ignore unknown JSON fields so an older deployed service
        // doesn't crash deserialising payloads from a newer peer that added an
        // optional field.
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }

    install(Compression) {
      gzip {
        priority = 1.0
      }
      deflate {
        priority = 10.0
      }
    }

    install(StatusPages) {
      exception<PayloadTooLargeException> { call, cause ->
        call.respondPayloadTooLarge(cause.message)
      }
      exception<io.ktor.server.plugins.BadRequestException> { call, cause ->
        val payloadTooLarge = cause.findPayloadTooLarge()
        if (payloadTooLarge != null) {
          call.respondPayloadTooLarge(payloadTooLarge.message)
          return@exception
        }
        val message = cause.cause?.message ?: cause.message ?: "Bad request"
        call.application.log.warn(
          "Bad request: ${call.safeUri}: $message (${call.diagnosticContext()})",
          cause.cause
        )
        try {
          call.respondText(message, status = HttpStatusCode.BadRequest)
        } catch (_: Exception) {
        }
      }
      exception<Throwable> { call, cause ->
        val payloadTooLarge = cause.findPayloadTooLarge()
        if (payloadTooLarge != null) {
          call.respondPayloadTooLarge(payloadTooLarge.message)
          return@exception
        }
        call.application.log.error(
          "Request failed: ${call.safeUri} (${call.diagnosticContext()})",
          cause
        )
        try {
          call.respond(HttpStatusCode.InternalServerError)
        } catch (_: Exception) {
        }
      }
    }

    install(CallId) {
      generate { UUID.randomUUID().toString() }
      verify { it.isNotEmpty() }
    }

    if (telemetry != null) {
      install(MicrometerMetrics) {
        registry = telemetry.appRegistry
        distinctNotRegisteredRoutes = false
        meterBinders = emptyList()
      }
    }

    install(CallLogging) {
      level = Level.DEBUG
      callIdMdc("request-id")
      format { call ->
        val status = call.response.status()
        val httpMethod = call.request.httpMethod.value
        val uri = call.safeUri
        val headers = if (allowHeadersInLog) {
          call.request.headers.entries().joinToString("; ") { (name, values) -> "$name: ${redactIdentityHeaders(name, values)}" }
        } else {
          "not-allowed"
        }

        "Status:  $status, HTTP method: $httpMethod, URI: $uri, Headers: $headers"
      }
      filter { call -> call.request.path() != "/" && call.request.path() != "/metrics" }
    }
    routing {
      get("/") {
        call.respondText("Ok")
      }
      if (telemetry != null) {
        get("/metrics") {
          call.respondOutputStream(ContentType.parse("text/plain; version=0.0.4; charset=utf-8")) {
            telemetry.scrapeInto(this)
          }
        }
      }
    }

    routes()
  }
