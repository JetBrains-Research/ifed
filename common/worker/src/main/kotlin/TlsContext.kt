package org.jetbrains.ifed.common.worker

data class TlsContext(
  val certPath: String? = null,
  val keyPath: String? = null,
  val caPath: String? = null,
  val required: Boolean = true,
) {
  val isConfigured: Boolean
    get() = certPath != null && keyPath != null && caPath != null

  companion object {
    val DISABLED = TlsContext(required = false)

    fun fromEnv(): TlsContext = TlsContext(
      certPath = System.getenv("TEMPORAL_TLS_CERT"),
      keyPath = System.getenv("TEMPORAL_TLS_KEY"),
      caPath = System.getenv("TEMPORAL_TLS_CA"),
      required = System.getenv("REQUIRE_TLS")?.toBoolean() ?: true,
    )
  }
}
