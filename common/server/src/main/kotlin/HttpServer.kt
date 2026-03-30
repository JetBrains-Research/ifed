package org.jetbrains.ifed.common.server

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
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
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.event.Level
import java.util.*

private val allowHeadersInLog = System.getenv("ALLOW_HEADERS_IN_LOG")?.toBoolean() ?: false

private fun ApplicationCall.diagnosticContext(): String {
  val remote = request.local.remoteAddress
  val ct = request.contentType()
  val cl = request.headers["Content-Length"]
  return "remote=$remote, contentType=$ct, contentLength=$cl"
}

private const val MAX_BODY_SIZE_BYTES = 1L * 1024 * 1024 // 1 MB

fun createServer(
  port: Int,
  host: String = "0.0.0.0",
  responseWriteTimeoutSeconds: Int = 120,
  routes: Application.() -> Unit = {},
) = embeddedServer(Netty, configure = {
    connectors.add(EngineConnectorBuilder().apply {
      this.port = port
      this.host = host
    })
    this.responseWriteTimeoutSeconds = responseWriteTimeoutSeconds
  }) {
    intercept(ApplicationCallPipeline.Plugins) {
      val contentLength = call.request.headers["Content-Length"]?.toLongOrNull()
      if (contentLength != null && contentLength > MAX_BODY_SIZE_BYTES) {
        call.respond(HttpStatusCode.PayloadTooLarge, "Request body too large (max 1 MB)")
        finish()
        return@intercept
      }
    }

    receivePipeline.intercept(ApplicationReceivePipeline.Before) { value ->
      if (value !is ByteReadChannel) return@intercept
      val chunkSize = 8192
      val buffer = ByteArray(chunkSize)
      val accumulated = java.io.ByteArrayOutputStream()
      while (!value.isClosedForRead) {
        val read = value.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break
        accumulated.write(buffer, 0, read)
        if (accumulated.size() > MAX_BODY_SIZE_BYTES) {
          value.cancel()
          throw io.ktor.server.plugins.BadRequestException("Request body too large (max 1 MB)")
        }
      }
      proceedWith(ByteReadChannel(accumulated.toByteArray()))
    }

    install(ContentNegotiation) {
      register(ContentType.Application.ProtoBuf, ProtobufConverter())
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        enable(SerializationFeature.INDENT_OUTPUT)
        setSerializationInclusion(JsonInclude.Include.NON_NULL)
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
      exception<io.ktor.server.plugins.BadRequestException> { call, cause ->
        val message = cause.cause?.message ?: cause.message ?: "Bad request"
        call.application.log.warn(
          "Bad request: ${call.request.uri}: $message (${call.diagnosticContext()})",
          cause.cause
        )
        try {
          call.respondText(message, status = HttpStatusCode.BadRequest)
        } catch (_: Exception) {
        }
      }
      exception<Throwable> { call, cause ->
        call.application.log.error(
          "Request failed: ${call.request.uri} (${call.diagnosticContext()})",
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

    install(CallLogging) {
      level = Level.DEBUG
      callIdMdc("request-id")
      format { call ->
        val status = call.response.status()
        val httpMethod = call.request.httpMethod.value
        val uri = call.request.uri
        val headers = if (allowHeadersInLog) {
          call.request.headers.entries().joinToString("; ") { (name, values) -> "$name: $values" }
        } else {
          "not-allowed"
        }

        "Status:  $status, HTTP method: $httpMethod, URI: $uri, Headers: $headers"
      }
      filter { call -> call.request.path() != "/" }
    }
    routing {
      get("/") {
        call.respondText("Ok")
      }
    }

    routes()
  }
