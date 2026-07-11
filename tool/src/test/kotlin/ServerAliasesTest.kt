package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerAliasesTest {

  @Test
  fun `dev alias resolves per-service host ports plus http storage`() {
    val t = resolveServer("dev", devMode = true)
    assertEquals("http://localhost:55004", t.driver)
    assertEquals("http://localhost:55006", t.executor)
    assertEquals("http://localhost:55005", t.assigner)
    assertEquals(ArtifactStorageSpec.Http("http://localhost:55003"), t.storage)
  }

  @Test
  fun `docker alias resolves to the gateway plus http storage`() {
    val t = resolveServer("docker", devMode = true)
    assertEquals("http://localhost:15080", t.driver)
    assertEquals("http://localhost:15080", t.executor)
    assertEquals("http://localhost:15080", t.assigner)
    assertEquals(ArtifactStorageSpec.Http("http://localhost:15003"), t.storage)
  }

  @Test
  fun `dev aliases are rejected without dev mode`() {
    assertFailsWith<IllegalArgumentException> { resolveServer("dev", devMode = false) }
    assertFailsWith<IllegalArgumentException> { resolveServer("docker", devMode = false) }
  }

  @Test
  fun `named remote aliases are uniform with server-provided storage regardless of dev mode`() {
    val t = resolveServer("stgn", devMode = false)
    assertEquals("https://stgn.ifed.jbf.app", t.driver)
    assertEquals("https://stgn.ifed.jbf.app", t.executor)
    assertEquals("https://stgn.ifed.jbf.app", t.assigner)
    assertNull(t.storage)
  }

  @Test
  fun `a raw url resolves uniformly with no storage override`() {
    val t = resolveServer("http://example.com:8080", devMode = false)
    assertEquals("http://example.com:8080", t.driver)
    assertEquals("http://example.com:8080", t.executor)
    assertEquals("http://example.com:8080", t.assigner)
    assertNull(t.storage)
  }

  @Test
  fun `server help lists dev aliases only in dev mode`() {
    assertTrue(serverOptionHelp(devMode = true).contains("dev, docker"))
    assertFalse(serverOptionHelp(devMode = false).contains("docker"))
  }
}
