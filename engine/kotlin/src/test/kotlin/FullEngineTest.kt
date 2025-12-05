package org.jetbrains.ifed.engine.kotlin

import org.junit.jupiter.api.io.TempDir
import java.io.File

class FullEngineTest {
  @TempDir
  lateinit var tempDir: File
  val engine = KotlinAgentEngine()

  fun `end to end test with all phases`() {
    // todo
  }
}
