package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.test.AbstractProcessIsolationTest
import org.junit.jupiter.api.*
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Path

@EnabledOnOs(OS.LINUX)
class LinuxProcessIsolationTest : AbstractProcessIsolationTest() {
  companion object {
    val defaultClasspath = System.getProperty("java.class.path").split(File.pathSeparator).map { Path.of(it) }
    val defaultFactory = LinuxProcessIsolationFactory(IsolationConfig(512, 1, defaultClasspath))

    @AfterAll
    @JvmStatic
    fun closeFactories() {
      defaultFactory.close()
    }
  }

  private var extraFactory: LinuxProcessIsolationFactory? = null

  override fun createIsolation(memoryLimitMb: Int, cpuLimit: Int): ProcessIsolation {
    if (memoryLimitMb != 512 || cpuLimit != 1) {
      val factory = LinuxProcessIsolationFactory(IsolationConfig(memoryLimitMb, cpuLimit, defaultClasspath))
      extraFactory = factory
      return factory.create(workerId)
    }
    return defaultFactory.create(workerId)
  }

  @AfterEach
  override fun tearDown() {
    super.tearDown()
    extraFactory?.close()
    extraFactory = null
  }

  @Test
  override fun symlinkInOutputDirBlocked() {
    Assumptions.assumeTrue(
      ProcessBuilder("sh", "-c", "command -v cc").start().waitFor() == 0,
      "C compiler not available — seccomp helper cannot be built"
    )
    super.symlinkInOutputDirBlocked()
  }
}
