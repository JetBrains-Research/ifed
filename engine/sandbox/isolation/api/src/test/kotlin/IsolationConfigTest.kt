package org.jetbrains.ifed.engine.sandbox.isolation.api

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*

class IsolationConfigTest {
  @Test
  fun `flags separate total heap direct and materialization budgets`() {
    val config = IsolationConfig(memoryLimitMb = 1024, cpuLimit = 1)
    val flags = config.jvmResourceFlags(Path.of("/tmp"))
    assertTrue("-Xmx256m" in flags)
    assertTrue("-XX:MaxDirectMemorySize=64m" in flags)
    assertTrue("-Difed.worker.materializationLimitBytes=134217728" in flags)
    assertTrue("-Difed.worker.memoryLimitMb=1024" in flags)
    assertTrue("-Difed.worker.memoryLimitEnforced=false" in flags)
    assertTrue("-Difed.worker.memoryLimitEnforced=true" in config.jvmResourceFlags(Path.of("/tmp"), true))
  }

  @Test
  fun `total budget must permit positive internal budgets and byte conversion does not overflow`() {
    for (total in listOf(Int.MIN_VALUE, -1, 0, 15)) {
      assertFailsWith<IllegalArgumentException> { IsolationConfig(total, 1) }
    }
    val minimum = IsolationConfig(16, 1).jvmResourceFlags(Path.of("/tmp"))
    assertTrue("-Xmx4m" in minimum)
    assertTrue("-XX:MaxDirectMemorySize=1m" in minimum)
    assertTrue("-Difed.worker.materializationLimitBytes=2097152" in minimum)
    assertTrue("-Difed.worker.materializationLimitBytes=281474975662080" in
      IsolationConfig(Int.MAX_VALUE, 1).jvmResourceFlags(Path.of("/tmp")))
  }

  @Test
  fun `copying a new total recalculates every internal budget`() {
    val config = IsolationConfig(1024, 1).copy(memoryLimitMb = 2048)
    val flags = config.jvmResourceFlags(Path.of("/tmp"))
    assertTrue("-Xmx512m" in flags)
    assertTrue("-XX:MaxDirectMemorySize=128m" in flags)
    assertTrue("-Difed.worker.materializationLimitBytes=268435456" in flags)
    assertTrue("-Difed.worker.memoryLimitMb=2048" in flags)
  }

  @Test
  fun `heap exhaustion terminates even when task catches OutOfMemoryError`(@TempDir dir: Path) {
    val source = dir.resolve("MemoryProbe.java")
    Files.writeString(source, """
      class MemoryProbe {
        public static void main(String[] args) {
          try { byte[] bytes = new byte[64 * 1024 * 1024]; System.out.println(bytes.length); }
          catch (OutOfMemoryError e) { System.out.println("TASK_SURVIVED"); }
        }
      }
    """.trimIndent())
    val config = IsolationConfig(128, 1)
    val log = dir.resolve("probe.log")
    val process = ProcessBuilder(listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString()) +
      config.jvmResourceFlags(dir) + source.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    try {
      assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Memory probe did not terminate")
      assertNotEquals(0, process.exitValue())
      val output = Files.readString(log)
      assertTrue(output.contains("Terminating due to java.lang.OutOfMemoryError"), output)
      assertFalse(output.contains("TASK_SURVIVED"), output)
    } finally {
      process.destroyForcibly()
    }
  }
}
