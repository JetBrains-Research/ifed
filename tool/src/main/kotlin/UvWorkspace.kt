package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.toml.TomlFactory

/**
 * Task-layout questions about a pyproject.toml. Client-side only: a plan carries its
 * code and its pure-python dependencies inside the compiled bundle, so nothing the
 * executor does depends on the file — and a plan may be built where there is none.
 */
object UvWorkspace {
  private val reader = ObjectMapper(TomlFactory())

  fun declaresWorkspace(pyprojectContent: String): Boolean =
    !reader.readTree(pyprojectContent).at("/tool/uv/workspace").isMissingNode
}
