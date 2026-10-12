package org.jetbrains.ifed.auth.apikey

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LoginDiscoveryRouteTest {
  @Test
  fun `serves configured public device client without authentication`() = testApplication {
    application { routing { loginDiscoveryRoute(LoginConfig("client", "public-secret")) } }
    val response = client.get("/.well-known/ifed-login")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    val config = jacksonObjectMapper().readTree(response.bodyAsText())
    assertEquals("google_device", config["provider"].asText())
    assertEquals("client", config["client_id"].asText())
    assertEquals("public-secret", config["client_secret"].asText())
  }

  @Test
  fun `unconfigured server does not publish login settings`() = testApplication {
    application { routing { loginDiscoveryRoute(null) } }
    assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/ifed-login").status)
  }
}
