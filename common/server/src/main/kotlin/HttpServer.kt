package org.jetbrains.ifed.common.server

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.event.Level
import java.util.*

fun createServer(port: Int, host: String = "0.0.0.0", routes: Application.() -> Unit = {}) =
  embeddedServer(CIO, port = port, host = host) {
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
        call.application.log.warn("Bad request: ${call.request.uri}: ${cause.message}", cause.cause)
        call.respond(HttpStatusCode.BadRequest)
      }
      exception<Throwable> { call, cause ->
        call.application.log.error("Request failed: ${call.request.uri}", cause)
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
        val allowHeadersInLog = System.getenv("ALLOW_HEADERS_IN_LOG")?.toBoolean() ?: false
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
