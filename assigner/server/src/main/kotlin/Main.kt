package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv

fun main() {
  val ctx = AssignerContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    protocol = FederatedProtocolContext(
      gatewayEndpoint = requireEnv("GATEWAY_ENDPOINT"),
      storageMirror = System.getenv("ARTIFACT_STORAGE_MIRROR"),
      storageMirrorAgent = System.getenv("ARTIFACT_STORAGE_MIRROR_AGENT"),
      startToAssignTimeout = durationEnv("START_TO_ASSIGN_TIMEOUT_SEC", 60),
      assignToSubmitTimeout = durationEnv("ASSIGN_TO_SUBMIT_TIMEOUT_SEC", 600),
      eligibilityAcceptDelayMin = durationEnv("ELIGIBILITY_ACCEPT_DELAY_MIN_SEC", 0),
      eligibilityAcceptDelayMax = durationEnv("ELIGIBILITY_ACCEPT_DELAY_MAX_SEC", 0),
      eligibilityRejectDelayMin = durationEnv("ELIGIBILITY_REJECT_DELAY_MIN_SEC", 60),
      eligibilityRejectDelayMax = durationEnv("ELIGIBILITY_REJECT_DELAY_MAX_SEC", 60),
    )
  )

  AssignerService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
