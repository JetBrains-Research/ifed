package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.engine.pytorch.common.Pyproject

data class PipInstallPolicy(
  val allowedIndexUrls: List<String>,
  val timeoutSecs: Long,
) {
  companion object {
    const val JETBRAINS_FED_INDEX = "https://packages.jetbrains.team/pypi/p/fed/python/simple/"
    val DEFAULT_ALLOWED_INDEXES = listOf(Pyproject.PYPI_INDEX, JETBRAINS_FED_INDEX)

    fun fromEnv(timeoutSecs: Long): PipInstallPolicy {
      val allowed = System.getenv("IFED_ALLOWED_PIP_INDEXES")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: DEFAULT_ALLOWED_INDEXES
      return PipInstallPolicy(allowed, timeoutSecs)
    }
  }
}
