package org.jetbrains.ifed.engine.sandbox.isolation.macos

import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.ProcessIsolation
import org.jetbrains.ifed.engine.sandbox.isolation.test.AbstractProcessIsolationTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Path

@EnabledOnOs(OS.MAC)
@Tag("sandbox")
class MacOsProcessIsolationTest : AbstractProcessIsolationTest() {
  override fun createIsolation(memoryLimitMb: Int, cpuLimit: Int): ProcessIsolation {
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { Path.of(it) }
    return MacOsProcessIsolationFactory(IsolationConfig(memoryLimitMb, cpuLimit, classpath)).create(workerId)
  }
}
