package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.pytorch.common.Pyproject

data class PipInstallPolicy(
  val allowedIndexUrls: List<String>,
  val timeoutSecs: Long,
) {
  companion object {
    /** PyPI is the only universal default; private indices are supplied by the operator
     * via IFED_ALLOWED_PIP_INDEXES (or an explicit `default` from the caller). */
    val DEFAULT_ALLOWED_INDEXES = listOf(Pyproject.PYPI_INDEX)

    fun fromEnv(timeoutSecs: Long, default: List<String> = DEFAULT_ALLOWED_INDEXES): PipInstallPolicy {
      val allowed = System.getenv("IFED_ALLOWED_PIP_INDEXES")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: default
      return PipInstallPolicy(allowed, timeoutSecs)
    }
  }
}
