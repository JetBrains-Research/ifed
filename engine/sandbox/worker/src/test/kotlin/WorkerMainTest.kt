package org.jetbrains.ifed.engine.sandbox.worker

import org.junit.jupiter.api.Test
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WorkerMainTest {
  @Test
  fun `hardening preserves JVM bitness and removes credentials`() {
    val properties = Properties().apply {
      setProperty("os.arch", "aarch64")
      setProperty("sun.arch.data.model", "64")
      setProperty("com.ibm.vm.bitmode", "64")
      setProperty("java.io.tmpdir", "/worker/tmp")
      setProperty("ifed.accessToken", "secret")
      setProperty("user.home", "/private/home")
    }

    sanitizeSystemProperties(properties)

    assertEquals("64", properties.getProperty("sun.arch.data.model"))
    assertEquals("64", properties.getProperty("com.ibm.vm.bitmode"))
    assertEquals("aarch64", properties.getProperty("os.arch"))
    assertEquals("/worker/tmp", properties.getProperty("java.io.tmpdir"))
    assertFalse(properties.containsKey("ifed.accessToken"))
    assertFalse(properties.containsKey("user.home"))
  }
}
