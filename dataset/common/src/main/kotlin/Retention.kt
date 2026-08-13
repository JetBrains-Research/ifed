package org.jetbrains.ifed.dataset.common

import org.jetbrains.ifed.dataset.api.RetentionPolicy

// a null field inherits the agent-wide policy, the same per-field override @Dataset gives a typed writer
fun RetentionPolicy.inheriting(global: RetentionPolicy) = RetentionPolicy(
  maxSizeBytes = maxSizeBytes ?: global.maxSizeBytes,
  maxAge = maxAge ?: global.maxAge,
  maxWriteRpm = maxWriteRpm ?: global.maxWriteRpm,
)
