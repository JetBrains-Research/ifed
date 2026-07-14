package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.driver.api.temporal.RoundCatalogActivity
import org.jetbrains.ifed.driver.api.temporal.WriteFinalArgs
import org.jetbrains.ifed.driver.api.temporal.WriteRoundArgs

/** No-op round-catalog activity for workflow unit tests (durable manifest IO is covered elsewhere). */
class NoOpRoundCatalog : RoundCatalogActivity {
  override fun writeRound(args: WriteRoundArgs) {}
  override fun writeFinal(args: WriteFinalArgs) {}
}
