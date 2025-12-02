package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.FederatedProtocolV1Context
import org.jetbrains.ifed.assigner.core.FederatedProtocolV2Context
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv

fun main() {
  val ctx = AssignerContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    protocolV1 = FederatedProtocolV1Context(
      agentCallbackEndpoint = requireEnv("AGENT_CALLBACK_ENDPOINT"),
      storageMirror = System.getenv("ARTIFACT_STORAGE_MIRROR"),
      storageMirrorAgent = System.getenv("ARTIFACT_STORAGE_MIRROR_AGENT"),
      startToAssignTimeout = durationEnv("START_TO_ASSIGN_TIMEOUT_SEC", 60),
      assignToSubmitTimeout = durationEnv("ASSIGN_TO_SUBMIT_TIMEOUT_SEC", 600),
      acceptTimeout = durationEnv("ACCEPT_TIMEOUT_SEC", 0),
      rejectTimeout = durationEnv("REJECT_TIMEOUT_SEC", 60),
    ),
    protocolV2 = FederatedProtocolV2Context(
      assignRequestTimeout = durationEnv("ASSIGN_REQUEST_TIMEOUT_SEC", 30),
      contributionSizeLimitMb = System.getenv("CONTRIBUTION_SIZE_LIMIT_MB")?.toLong() ?: 100L
    ),
  )

  AssignerService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
