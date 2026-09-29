package org.jetbrains.ifed.agent.core

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path

internal fun resultOwner(path: Path): TaskResult = mockk {
  every { this@mockk.path } returns path
  every { close() } answers { Files.deleteIfExists(path); Unit }
}
