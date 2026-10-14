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
    assertEquals("http://localhost:55005", t.assigner)
    assertEquals(ArtifactStorageSpec.Http("http://localhost:55003"), t.storage)
  }

  @Test
  fun `docker alias resolves to the gateway plus http storage`() {
    val t = resolveServer("docker", devMode = true)
    assertEquals("http://localhost:15080", t.driver)
    assertEquals("http://localhost:15080", t.assigner)
    assertEquals(ArtifactStorageSpec.Http("http://localhost:15003"), t.storage)
  }

  @Test
  fun `dev aliases are rejected without dev mode`() {
    assertFailsWith<IllegalArgumentException> { resolveServer("dev", devMode = false) }
    assertFailsWith<IllegalArgumentException> { resolveServer("docker", devMode = false) }
  }

  @Test
  fun `a raw url resolves uniformly with no storage override`() {
    val t = resolveServer("http://example.com:8080", devMode = false)
    assertEquals("http://example.com:8080", t.driver)
    assertEquals("http://example.com:8080", t.assigner)
    assertNull(t.storage)
  }

  @Test
  fun `server help lists dev aliases only in dev mode`() {
    assertTrue(serverOptionHelp(devMode = true).contains("dev, docker"))
    assertFalse(serverOptionHelp(devMode = false).contains("docker"))
  }

  @Test
  fun `explicit option wins over configured server and missing server is actionable`() {
    assertEquals("https://explicit.example", selectedServer("https://explicit.example", "https://env.example"))
    assertEquals("https://env.example", selectedServer(null, "https://env.example"))
    val e = assertFailsWith<IllegalArgumentException> { selectedServer(null, null) }
    assertTrue(e.message!!.contains("IFED_SERVER"))
  }

  @Test
  fun `invalid remote URLs are rejected`() {
    for (value in listOf("prod", "stgn", "ftp://example.com", "https://user@example.com", "https://example.com?", "https://example.com#", "https://example.com/path with space", "https://example.com:99999")) {
      assertFailsWith<IllegalArgumentException>(value) { resolveServer(value, devMode = false) }
    }
    assertEquals("https://example.com/base", resolveServer("https://example.com/base///", devMode = false).driver)
  }

  @Test
  fun `simulation is not a resolvable remote and says which command takes it`() {
    val e = assertFailsWith<IllegalArgumentException> { resolveServer(SIMULATION, devMode = true) }
    assertTrue(e.message!!.contains("task run"), "message must point at the command: ${e.message}")
  }

  @Test
  fun `looksLikeServer spots local aliases and urls but not store paths`() {
    assertTrue(looksLikeServer("docker"))
    assertTrue(looksLikeServer("http://localhost:8080"))
    assertTrue(looksLikeServer("https://example.com"))
    assertFalse(looksLikeServer("./my-store"))
    assertFalse(looksLikeServer("datasets.yaml"))
    assertFalse(looksLikeServer("/var/data/store"))
    // A directory that merely starts with an alias name is still a path.
    assertFalse(looksLikeServer("remote-store"))
  }

  @Test
  fun `simulation is offered only where it is supported`() {
    assertTrue(serverOptionHelp(devMode = false, simulation = true).contains(SIMULATION))
    assertFalse(serverOptionHelp(devMode = false).contains(SIMULATION))
    // Guard against the help advertising a value resolveServer would reject.
    assertFalse(serverOptionHelp(devMode = true).contains(SIMULATION))
  }
}
