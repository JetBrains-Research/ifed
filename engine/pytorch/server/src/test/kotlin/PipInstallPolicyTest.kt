package org.jetbrains.ifed.engine.pytorch.server

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class PipInstallPolicyTest {

  @Test
  fun `constructor sets all fields`() {
    val policy = PipInstallPolicy(
      indexUrl = "https://pypi.org/simple/",
      extraAllowedHosts = listOf("host1.example.com"),
      timeoutSecs = 300L,
    )
    assertEquals("https://pypi.org/simple/", policy.indexUrl)
    assertEquals(listOf("host1.example.com"), policy.extraAllowedHosts)
    assertEquals(300L, policy.timeoutSecs)
  }

  @Test
  fun `data class copy works`() {
    val original = PipInstallPolicy(
      indexUrl = "https://pypi.org/simple/",
      extraAllowedHosts = emptyList(),
      timeoutSecs = 300L,
    )
    val modified = original.copy(timeoutSecs = 600L)
    assertEquals(600L, modified.timeoutSecs)
    assertEquals(original.indexUrl, modified.indexUrl)
  }
}
