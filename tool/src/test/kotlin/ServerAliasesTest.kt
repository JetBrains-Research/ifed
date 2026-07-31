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

  // Production is the environment users actually work against, so an omitted --server must
  // land there rather than on a local stack or staging.
  @Test
  fun `the default server is prod`() {
    assertEquals("prod", DEFAULT_SERVER)
    val t = resolveServer(DEFAULT_SERVER, devMode = false)
    assertEquals("https://ifed.jbf.app", t.driver)
  }

  @Test
  fun `simulation is not a resolvable remote and says which command takes it`() {
    val e = assertFailsWith<IllegalArgumentException> { resolveServer(SIMULATION, devMode = true) }
    assertTrue(e.message!!.contains("task run"), "message must point at the command: ${e.message}")
  }

  // `ifed agent` took the server positionally before it became an option; a stray alias in
  // the store slot must be recognised rather than reported as a missing file.
  @Test
  fun `looksLikeServer spots aliases and urls but not store paths`() {
    assertTrue(looksLikeServer("prod"))
    assertTrue(looksLikeServer("stgn"))
    assertTrue(looksLikeServer("docker"))
    assertTrue(looksLikeServer("http://localhost:8080"))
    assertTrue(looksLikeServer("https://ifed.jbf.app"))
    assertFalse(looksLikeServer("./my-store"))
    assertFalse(looksLikeServer("datasets.yaml"))
    assertFalse(looksLikeServer("/var/data/store"))
    // A directory that merely starts with an alias name is still a path.
    assertFalse(looksLikeServer("prod-store"))
  }

  @Test
  fun `simulation is offered only where it is supported`() {
    assertTrue(serverOptionHelp(devMode = false, simulation = true).contains(SIMULATION))
    assertFalse(serverOptionHelp(devMode = false).contains(SIMULATION))
    // Guard against the help advertising a value resolveServer would reject.
    assertFalse(serverOptionHelp(devMode = true).contains(SIMULATION))
  }
}
