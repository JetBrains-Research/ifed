package org.jetbrains.ifed.artifactStorage.api

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtifactPathsTest {

  @Test
  fun `server-minted agent ids are safe segments`() {
    assertTrue(ArtifactPaths.isSafeSegment("3f2504e0-4f89-11d3-9a0c-0305e82c3301"))
    assertTrue(ArtifactPaths.isSafeSegment("agent-1"))
    assertTrue(ArtifactPaths.isSafeSegment("a.b_c-1"))
    assertTrue(ArtifactPaths.isSafeSegment("a".repeat(128)))
  }

  @Test
  fun `separators, dot segments and control characters are not safe segments`() {
    val rejected = listOf("..", ".", "../evil", "a/b", "a\\b", "/abs", "", " ", "-lead", ".lead", "a b", "a\nb")
    for (candidate in rejected) {
      assertFalse(ArtifactPaths.isSafeSegment(candidate), "must reject: $candidate")
    }
    assertFalse(ArtifactPaths.isSafeSegment("a".repeat(129)))
  }

  @Test
  fun `task-shaped relative paths are safe`() {
    assertTrue(ArtifactPaths.isSafePath(""), "the empty no-artifact reference stays inside any prefix")
    assertTrue(ArtifactPaths.isSafePath("task-id/tmp/iterations/0/agent.state"))
    assertTrue(ArtifactPaths.isSafePath("deps/pytorch-agent-bridge/1.0.0/linux-x86_64-cpu.tar.gz"))
    assertTrue(ArtifactPaths.isSafePath("plan.pb"))
  }

  @Test
  fun `paths that escape, double up separators or carry control characters are unsafe`() {
    val rejected = listOf("/abs/path", "a//b", "a/../b", "../b", "a/./b", "a/", "a\\b", "a\nb")
    for (candidate in rejected) {
      assertFalse(ArtifactPaths.isSafePath(candidate), "must reject: $candidate")
    }
  }
}
