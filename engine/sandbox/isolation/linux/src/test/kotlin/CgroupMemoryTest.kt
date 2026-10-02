package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.*

class CgroupMemoryTest {
  private fun isolation(dir: Path, delegated: Boolean, setup: Boolean = true): LinuxProcessIsolation {
    val clone = Path.of("/proc/sys/kernel/unprivileged_userns_clone")
    assumeTrue(!clone.exists() || clone.readText().trim() == "1")
    return LinuxProcessIsolation(
      IsolationConfig(1024, 1), Path.of(System.getProperty("java.home")),
      Files.createDirectories(dir.resolve("tmp")), dir.resolve("root"),
      Files.createFile(dir.resolve("seccomp")), "test", if (delegated) dir.resolve("cgroup") else null,
    ).also { if (setup) it.setup() }
  }

  @Test
  fun `cgroup remains owned when limit configuration fails`(@TempDir dir: Path) {
    val isolation = isolation(dir, true, setup = false)
    val cgroup = dir.resolve("cgroup/ifed-worker-test")
    val invalidControl = Files.createDirectories(cgroup.resolve("memory.max"))
    assertFailsWith<java.io.IOException> { isolation.setup() }
    Files.delete(invalidControl)
    isolation.close()
    assertFalse(cgroup.exists())
    isolation.close()
  }

  @Test
  fun `cgroup caps total memory and local OOM events provide evidence`(@TempDir dir: Path) {
    val isolation = isolation(dir, true)
    val cgroup = dir.resolve("cgroup/ifed-worker-test")
    assertEquals("1073741824", cgroup.resolve("memory.max").readText())
    assertEquals("1", cgroup.resolve("memory.oom.group").readText())
    assertTrue("-Xmx256m" in isolation.java(emptyList()))
    assertTrue("-Difed.worker.memoryLimitEnforced=true" in isolation.java(emptyList()))
    assertNull(isolation.oomKillCount())
    cgroup.resolve("memory.events").writeText("oom 9\noom_kill 7\n")
    assertEquals(7L, isolation.oomKillCount())
    val local = cgroup.resolve("memory.events.local")
    local.writeText("oom 2\noom_kill 1\n")
    assertEquals(1L, isolation.oomKillCount())
    for (contents in listOf("oom_kill invalid", "oom_kill -1", "oom 3", "oom_kill 9999999999999999999999")) {
      local.writeText(contents)
      assertNull(isolation.oomKillCount())
    }
    Files.list(cgroup).use { files -> files.forEach(Files::delete) }
    isolation.close()
    assertFalse(cgroup.exists())
    assertNull(isolation.oomKillCount())
  }

  @Test
  fun `without delegated cgroups diagnostics report JVM-only limits`(@TempDir dir: Path) {
    isolation(dir, false).use {
      assertTrue("-Difed.worker.memoryLimitEnforced=false" in it.java(emptyList()))
      assertNull(it.oomKillCount())
    }
  }
}
