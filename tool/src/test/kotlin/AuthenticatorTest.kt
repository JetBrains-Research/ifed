package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class AuthenticatorTest {
  @Test
  fun `credentials use the Python SDK server URL cache key`() {
    val staging = Authenticator.credentialsFile("https://stgn.ifed.jbf.app")
    val production = Authenticator.credentialsFile("https://ifed.jbf.app")

    assertEquals("9fd65c20b9c4fe9c53511e36d5a3e07e9a8b597e989dd09eab629ee0da1cf5ab.json", staging.name)
    assertEquals("69526181c2d3242852b941fe4483860d361c7b83ff9672e6d6def25680c01f42.json", production.name)
    assertEquals(staging, Authenticator.credentialsFile("https://stgn.ifed.jbf.app/"))
    assertNotEquals(staging, production)
  }
}
