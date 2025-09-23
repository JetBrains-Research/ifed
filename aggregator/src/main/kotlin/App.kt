package org.jetbrains.aggregator

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port) {
        install(ContentNegotiation) {
            json()
        }
        routing {
            get("/") {
                call.respondText("Hello, Ktor! Try /ping or /time")
            }
            get("/ping") {
                call.respond(PingResponse(ok = true))
            }
            get("/time") {
                val now = ZonedDateTime.now().format(DateTimeFormatter.ISO_ZONED_DATE_TIME)
                call.respond(TimeResponse(now))
            }
        }
    }.start(wait = true)
}

@Serializable
private data class PingResponse(val ok: Boolean)

@Serializable
private data class TimeResponse(val isoTime: String)
