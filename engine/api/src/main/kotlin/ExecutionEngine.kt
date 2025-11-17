package org.jetbrains.ifed.engine.api

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString

interface ExecutionEngine {
  suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString

  // todo: remove this method, get client phase on sdk side, do not depend on iterationNumber
  suspend fun createClientPlan(plan: ByteString, iterationNumber: Long?): ByteString
}
