package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.serviceclient.WorkflowServiceStubs
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.http.TaskProgress
import org.jetbrains.ifed.driver.api.http.displayLine
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for the progress-to-percentage conversion logic in DriverCore.toTaskProgress().
 *
 * The percentage formula:
 *   totalWeight = 1 (init) + totalIterations * 5 (phases per iteration, cumulative)
 *   completedIterations = if INIT then 0 else (iteration - 1)
 *   currentPhaseWeight (cumulative within iter):
 *     INIT    -> 0.0
 *     PREPARE -> 0.0
 *     FEDERATE -> 1.0 + 2.0 * (submissionsReceived / submissionsExpected)   (1.0 if expected == 0)
 *     AGGREGATE -> 3.5
 *     FINALIZE  -> 5.0 if last iteration, 4.0 otherwise
 *   pastInit = if != INIT then 1.0 else 0.0
 *   currentWeight = pastInit + completedIterations * 5 + currentPhaseWeight
 *   percentage = (currentWeight / totalWeight * 100).toInt().coerceIn(0, 100)
 */
class TaskProgressCalculationTest {

  private val driverCore = DriverCore(
    client = WorkflowClient.newInstance(
      WorkflowServiceStubs.newLocalServiceStubs(),
      WorkflowClientOptions.newBuilder().setNamespace("default").build(),
    ),
    storageSpec = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
  )

  private fun toTaskProgress(p: IterationProgress) = driverCore.toTaskProgress(p)

  // --- Phase mapping ---

  @Test
  fun `INIT phase is mapped to IterationPhase INIT`() {
    val progress = iterationProgress(phase = IterationPhase.INIT, iteration = 0, total = 5)
    val result = toTaskProgress(progress)
    assertEquals(IterationPhase.INIT, result.phase)
  }

  @Test
  fun `PREPARE phase is mapped correctly`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 1, total = 5)
    val result = toTaskProgress(progress)
    assertEquals(IterationPhase.PREPARE, result.phase)
  }

  @Test
  fun `FEDERATE phase is mapped correctly`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 3, submExp = 10)
    val result = toTaskProgress(progress)
    assertEquals(IterationPhase.FEDERATE, result.phase)
  }

  @Test
  fun `AGGREGATE phase is mapped correctly`() {
    val progress = iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5)
    val result = toTaskProgress(progress)
    assertEquals(IterationPhase.AGGREGATE, result.phase)
  }

  @Test
  fun `FINALIZE phase is mapped correctly`() {
    val progress = iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 5)
    val result = toTaskProgress(progress)
    assertEquals(IterationPhase.FINALIZE, result.phase)
  }

  // --- Percentage: INIT ---

  @Test
  fun `INIT phase returns 0 percent`() {
    val progress = iterationProgress(phase = IterationPhase.INIT, iteration = 0, total = 5)
    val result = toTaskProgress(progress)
    assertEquals(0, result.percentage)
  }

  // --- Percentage: PREPARE ---

  @Test
  fun `PREPARE on iteration 1 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 1, total = 5)
    // totalWeight = 1 + 5*5 = 26
    // currentWeight = 1 (pastInit) + 0 (completed) * 5 + 0 (PREPARE) = 1
    // percentage = (1 / 26 * 100).toInt() = 3
    val result = toTaskProgress(progress)
    assertEquals(3, result.percentage)
  }

  @Test
  fun `PREPARE on iteration 3 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 3, total = 5)
    // totalWeight = 26, completedIterations = 2
    // currentWeight = 1 + 2*5 + 0 = 11
    // percentage = (11/26*100).toInt() = 42
    val result = toTaskProgress(progress)
    assertEquals(42, result.percentage)
  }

  // --- Percentage: FEDERATE ---

  @Test
  fun `FEDERATE with 3 of 10 submissions on iteration 1 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 3, submExp = 10)
    // totalWeight = 26
    // currentPhaseWeight = 1.0 + 2.0 * 3/10 = 1.6
    // currentWeight = 1 + 0*5 + 1.6 = 2.6
    // percentage = (2.6/26*100).toInt() = 10
    val result = toTaskProgress(progress)
    assertEquals(10, result.percentage)
  }

  @Test
  fun `FEDERATE start advances bar past PREPARE`() {
    val prepare = toTaskProgress(iterationProgress(phase = IterationPhase.PREPARE, iteration = 1, total = 5))
    val federateStart = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 0, submExp = 10)
    )
    // FEDERATE start is at base 1.0 cumulative; PREPARE is at 0. Bar must visibly advance.
    assertTrue(
      federateStart.percentage > prepare.percentage,
      "FEDERATE start (${federateStart.percentage}%) must exceed PREPARE (${prepare.percentage}%)"
    )
  }

  @Test
  fun `FEDERATE with all submissions received is below AGGREGATE`() {
    val federateDone = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 10, submExp = 10)
    )
    val aggregate = toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5))
    // FEDERATE complete = 3.0, AGGREGATE = 3.5 — bar still advances on phase transition.
    assertTrue(
      aggregate.percentage > federateDone.percentage,
      "AGGREGATE (${aggregate.percentage}%) must exceed FEDERATE-complete (${federateDone.percentage}%)"
    )
  }

  @Test
  fun `FEDERATE with 0 submissions expected returns base FEDERATE weight`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 0, submExp = 0)
    // currentPhaseWeight = 1.0 (base, guard against division by zero)
    // currentWeight = 1 + 0 + 1.0 = 2.0
    // percentage = (2/26*100).toInt() = 7
    val result = toTaskProgress(progress)
    assertEquals(7, result.percentage)
  }

  // --- Percentage: AGGREGATE ---

  @Test
  fun `AGGREGATE on iteration 1 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5)
    // currentWeight = 1 + 0*5 + 3.5 = 4.5
    // percentage = (4.5/26*100).toInt() = 17
    val result = toTaskProgress(progress)
    assertEquals(17, result.percentage)
  }

  // --- Percentage: FINALIZE ---

  @Test
  fun `FINALIZE on last iteration of 5 returns 100 percent`() {
    val progress = iterationProgress(phase = IterationPhase.FINALIZE, iteration = 5, total = 5)
    // totalWeight = 26, completedIterations = 4
    // currentWeight = 1 + 4*5 + 5 = 26 (last iteration FINALIZE = 5.0)
    // percentage = (26/26*100).toInt() = 100
    val result = toTaskProgress(progress)
    assertEquals(100, result.percentage)
  }

  @Test
  fun `FINALIZE on last iteration never exceeds 100 percent`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 1))
    assertTrue(result.percentage <= 100)
  }

  @Test
  fun `FINALIZE on iteration 1 of 1 returns 100 percent`() {
    val progress = iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 1)
    // totalWeight = 1 + 1*5 = 6, completedIterations = 0
    // currentWeight = 1 + 0*5 + 5 = 6 (last iteration FINALIZE = 5.0)
    // percentage = (6/6*100).toInt() = 100
    val result = toTaskProgress(progress)
    assertEquals(100, result.percentage)
  }

  // --- Field pass-through ---

  @Test
  fun `toTaskProgress preserves iteration number`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 3, total = 10)
    val result = toTaskProgress(progress)
    assertEquals(3L, result.currentIteration)
  }

  @Test
  fun `toTaskProgress preserves total iterations`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 3, total = 10)
    val result = toTaskProgress(progress)
    assertEquals(10L, result.totalIterations)
  }

  @Test
  fun `toTaskProgress preserves submissions received`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 7, submExp = 10)
    val result = toTaskProgress(progress)
    assertEquals(7, result.submissionsReceived)
  }

  @Test
  fun `toTaskProgress preserves submissions expected`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 7, submExp = 10)
    val result = toTaskProgress(progress)
    assertEquals(10, result.submissionsExpected)
  }

  // --- Edge cases ---

  @Test
  fun `single iteration task FINALIZE reaches 100 percent`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 1))
    assertEquals(100, result.percentage)
  }

  @Test
  fun `percentage is always non-negative`() {
    val progress = iterationProgress(phase = IterationPhase.INIT, iteration = 0, total = 0)
    val result = toTaskProgress(progress)
    assertTrue(result.percentage >= 0)
  }

  @Test
  fun `percentage increases monotonically across phases in same iteration`() {
    val total = 5L
    val iteration = 2L
    val phases = listOf(IterationPhase.PREPARE, IterationPhase.FEDERATE, IterationPhase.AGGREGATE, IterationPhase.FINALIZE)
    val percentages = phases.map { phase ->
      val submRec = if (phase == IterationPhase.FEDERATE) 5 else 0
      val submExp = if (phase == IterationPhase.FEDERATE) 10 else 0
      toTaskProgress(
        iterationProgress(phase = phase, iteration = iteration, total = total, submRec = submRec, submExp = submExp)
      ).percentage
    }
    for (i in 0 until percentages.size - 1) {
      assertTrue(percentages[i] <= percentages[i + 1],
        "Expected percentage to be non-decreasing but got ${percentages[i]} > ${percentages[i + 1]} at phase ${phases[i]}")
    }
  }

  // --- totalIterations == 0 (client-driven, indeterminate) ---

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for INIT`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.INIT, iteration = 0, total = 0))
    assertEquals(0, result.percentage)
  }

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for PREPARE`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.PREPARE, iteration = 1, total = 0))
    assertEquals(0, result.percentage)
  }

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for FEDERATE`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 0, submRec = 5, submExp = 10))
    assertEquals(0, result.percentage)
  }

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for AGGREGATE`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 0))
    assertEquals(0, result.percentage)
  }

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for FINALIZE`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 0))
    assertEquals(0, result.percentage)
  }

  @Test
  fun `toTaskProgress with totalIterations 0 preserves currentIteration and phase`() {
    val result = toTaskProgress(iterationProgress(phase = IterationPhase.FEDERATE, iteration = 3, total = 0, submRec = 2, submExp = 5))
    assertEquals(3L, result.currentIteration)
    assertEquals(IterationPhase.FEDERATE, result.phase)
    assertEquals(0L, result.totalIterations)
  }

  // --- displayLine: renders ? when totalIterations == 0 ---

  @Test
  fun `displayLine renders question mark for unknown total`() {
    val progress = TaskProgress(
      currentIteration = 3,
      totalIterations = 0,
      phase = IterationPhase.PREPARE,
      submissionsReceived = 0,
      submissionsExpected = 0,
      percentage = 0,
    )
    val line = progress.displayLine()
    assertTrue(line.contains("3/?")) { "displayLine must render 3/? for unknown total; got: $line" }
  }

  @Test
  fun `displayLine renders known total when totalIterations is positive`() {
    val progress = TaskProgress(
      currentIteration = 2,
      totalIterations = 5,
      phase = IterationPhase.PREPARE,
      submissionsReceived = 0,
      submissionsExpected = 0,
      percentage = 42,
    )
    val line = progress.displayLine()
    assertTrue(line.contains("2/5")) { "displayLine must render 2/5 for known total; got: $line" }
  }

  private fun iterationProgress(
    phase: IterationPhase,
    iteration: Long,
    total: Long,
    submRec: Int = 0,
    submExp: Int = 0,
  ) = IterationProgress(
    iteration = iteration,
    totalIterations = total,
    phase = phase,
    submissionsReceived = submRec,
    submissionsExpected = submExp,
  )
}
