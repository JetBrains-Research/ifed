package org.jetbrains.ifed.driver.api.temporal

import io.temporal.activity.ActivityInterface
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg

/**
 * Durable per-round result catalog. The task workflow records each finalized round (and the
 * final promoted state) through this activity so that `getRound` reads the manifest from
 * artifact storage rather than ever-growing workflow state — surviving continue-as-new and
 * workflow completion. Persisted at `tasks/<taskId>/rounds/<round>.json` and `tasks/<taskId>/final.json`.
 */
@NoArg
data class RoundManifest(
  val taskId: String,
  val round: Long,
  val path: String,
  val checksum: String,
  val finalizedAtEpochMs: Long,
  val expiresAtEpochMs: Long,
)

@NoArg
data class FinalManifest(
  val taskId: String,
  val targetState: ArtifactReference?, // null for a no-result completion
  val completedRounds: Long,
  val finalizedAtEpochMs: Long,
)

@NoArg
data class WriteRoundArgs(
  val storage: ArtifactStorageSpec,
  val manifest: RoundManifest,
)

@NoArg
data class WriteFinalArgs(
  val storage: ArtifactStorageSpec,
  val manifest: FinalManifest,
)

@ActivityInterface
interface RoundCatalogActivity {
  fun writeRound(args: WriteRoundArgs)
  fun writeFinal(args: WriteFinalArgs)
}
