package org.jetbrains.ifed.common.server

import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun createServer(port: Int, routes: Application.() -> Unit = {}) =
    embeddedServer(CIO, port = port) {
        install(ContentNegotiation) {
            json()
            register(ContentType.Application.ProtoBuf, ProtobufConverter())
        }
        routing {
            get("/") {
                call.respondText("Ok")
            }
        }

        routes()
    }