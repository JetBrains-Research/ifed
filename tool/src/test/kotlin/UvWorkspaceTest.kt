package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UvWorkspaceTest {

  @Test
  fun `workspace table is detected`() {
    assertTrue(UvWorkspace.declaresWorkspace("[tool.uv.workspace]\nmembers = [\"a\"]\n"))
    assertFalse(UvWorkspace.declaresWorkspace("[project]\nname = \"solo\"\n"))
  }
}
