package org.jetbrains.ifed.agent.core

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path

internal fun resultOwner(path: Path): TaskResult {
  var collected = emptyList<org.jetbrains.ifed.engine.api.common.ExecutionWarning>()
  return mockk {
    every { warnings } answers { collected }
    every { warnings = any() } answers { collected = firstArg() }
    every { this@mockk.path } returns path
    every { close() } answers { Files.deleteIfExists(path); Unit }
  }
}
