package org.jetbrains.ifed.tool

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LoginDiscoveryTest {
  @Test
  fun `discovers device login configuration from the selected server`() = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/.well-known/ifed-login") { exchange ->
      val bytes = """{"provider":"google_device","client_id":"id","client_secret":"public-secret"}"""
        .toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val url = "http://127.0.0.1:${server.address.port}"
      val config = LoginDiscoveryClient().use { it.fetch("$url/") }
      assertEquals(LoginDiscovery("google_device", "id", "public-secret"), config)
      assertEquals(Authenticator.credentialsFile(url), Authenticator.credentialsFile("$url/"))
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun `does not silently use login settings from another provider`() = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/.well-known/ifed-login") { exchange ->
      val bytes = """{"provider":"other","client_id":"id","client_secret":"secret"}""".toByteArray()
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      assertFailsWith<IllegalArgumentException> {
        LoginDiscoveryClient().use { it.fetch("http://127.0.0.1:${server.address.port}") }
      }
    } finally {
      server.stop(0)
    }
    Unit
  }
}
