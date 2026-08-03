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
 * The percentage formula (equal-weight units — one submission counts as much as one server stage).
 * totalIterations <= 0 means a client-driven session with no known end, which returns 0 up front:
 *   unitsPerIteration = 3 (PREPARE, AGGREGATE, FINALIZE) + submissionsExpected
 *   totalUnits = 1 (init) + totalIterations * unitsPerIteration
 *   completedIterations = if INIT then 0 else (iteration - 1)
 *   phaseUnits (cumulative within iter):
 *     INIT      -> 0
 *     PREPARE   -> 0
 *     FEDERATE  -> 1 + min(submissionsReceived, submissionsExpected)
 *     AGGREGATE -> 1 + submissionsExpected
 *     FINALIZE  -> unitsPerIteration if last iteration, else 2 + submissionsExpected
 *   pastInit = if != INIT then 1 else 0
 *   currentUnits = pastInit + completedIterations * unitsPerIteration + phaseUnits
 *   percentage = (currentUnits * 100 / totalUnits).coerceIn(0, 100)
 *
 * Production always reports submissionsExpected = the iteration's cardinality (seeded by
 * FederatedTaskWorkflowImpl), so these tests keep it constant across phases too.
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
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 3)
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
    // unitsPerIteration = 3 + 10 = 13, totalUnits = 1 + 5*13 = 66
    // currentUnits = 1 (pastInit) + 0 (completed) * 13 + 0 (PREPARE) = 1
    // percentage = 1*100/66 = 1
    val result = toTaskProgress(progress)
    assertEquals(1, result.percentage)
  }

  @Test
  fun `PREPARE on iteration 3 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.PREPARE, iteration = 3, total = 5)
    // currentUnits = 1 + 2*13 + 0 = 27; 27*100/66 = 40
    val result = toTaskProgress(progress)
    assertEquals(40, result.percentage)
  }

  // --- Percentage: FEDERATE ---

  @Test
  fun `FEDERATE with 3 of 10 submissions on iteration 1 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 3)
    // phaseUnits = 1 + 3 = 4; currentUnits = 1 + 0 + 4 = 5; 5*100/66 = 7
    val result = toTaskProgress(progress)
    assertEquals(7, result.percentage)
  }

  @Test
  fun `FEDERATE start advances bar past PREPARE`() {
    val prepare = toTaskProgress(iterationProgress(phase = IterationPhase.PREPARE, iteration = 1, total = 5))
    val federateStart = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 0)
    )
    assertTrue(
      federateStart.percentage > prepare.percentage,
      "FEDERATE start (${federateStart.percentage}%) must exceed PREPARE (${prepare.percentage}%)"
    )
  }

  @Test
  fun `each submission advances the bar`() {
    // The point of equal-weight units: the bar moves on every single submission, not
    // once per phase. With cardinality 10 and 13 units per iteration, one submission is
    // ~1.5% of a 5-iteration task, so consecutive counts must differ.
    val percentages = (0..10).map { received ->
      toTaskProgress(
        iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = received)
      ).percentage
    }
    for (i in 0 until percentages.size - 1) {
      assertTrue(
        percentages[i + 1] > percentages[i],
        "submission ${i + 1} must advance the bar: ${percentages[i]}% -> ${percentages[i + 1]}%"
      )
    }
  }

  @Test
  fun `FEDERATE submissions received above expected is clamped`() {
    val clamped = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 25)
    )
    val full = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 10)
    )
    assertEquals(full.percentage, clamped.percentage)
  }

  @Test
  fun `FEDERATE complete and AGGREGATE are the same point`() {
    val federateDone = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 10)
    )
    val aggregate = toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5))
    // All submissions in == aggregation starting. Equal weights make these one instant,
    // so the transition must not move the bar backwards or double-count.
    assertEquals(federateDone.percentage, aggregate.percentage)
  }

  @Test
  fun `AGGREGATE exceeds FEDERATE with an outstanding submission`() {
    val federate = toTaskProgress(
      iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 9)
    )
    val aggregate = toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5))
    assertTrue(
      aggregate.percentage > federate.percentage,
      "AGGREGATE (${aggregate.percentage}%) must exceed FEDERATE at 9/10 (${federate.percentage}%)"
    )
  }

  @Test
  fun `FEDERATE with 0 submissions expected returns base FEDERATE weight`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submExp = 0)
    // unitsPerIteration = 3, totalUnits = 1 + 5*3 = 16
    // phaseUnits = 1 + 0; currentUnits = 1 + 0 + 1 = 2; 2*100/16 = 12
    val result = toTaskProgress(progress)
    assertEquals(12, result.percentage)
  }

  // --- Percentage: AGGREGATE ---

  @Test
  fun `AGGREGATE on iteration 1 of 5 returns correct percentage`() {
    val progress = iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5)
    // phaseUnits = 1 + 10 = 11; currentUnits = 1 + 0 + 11 = 12; 12*100/66 = 18
    val result = toTaskProgress(progress)
    assertEquals(18, result.percentage)
  }

  // --- Percentage: FINALIZE ---

  @Test
  fun `FINALIZE on a non-final iteration advances past AGGREGATE`() {
    val aggregate = toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = 1, total = 5))
    val finalize = toTaskProgress(iterationProgress(phase = IterationPhase.FINALIZE, iteration = 1, total = 5))
    // phaseUnits = 2 + 10 = 12; currentUnits = 13; 13*100/66 = 19
    assertEquals(19, finalize.percentage)
    assertTrue(finalize.percentage > aggregate.percentage)
  }

  @Test
  fun `FINALIZE on last iteration of 5 returns 100 percent`() {
    val progress = iterationProgress(phase = IterationPhase.FINALIZE, iteration = 5, total = 5)
    // currentUnits = 1 + 4*13 + 13 = 66 = totalUnits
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
    // totalUnits = 1 + 1*13 = 14; currentUnits = 1 + 0 + 13 = 14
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
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 7)
    val result = toTaskProgress(progress)
    assertEquals(7, result.submissionsReceived)
  }

  @Test
  fun `toTaskProgress preserves submissions expected`() {
    val progress = iterationProgress(phase = IterationPhase.FEDERATE, iteration = 1, total = 5, submRec = 7)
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
      toTaskProgress(
        iterationProgress(phase = phase, iteration = iteration, total = total, submRec = submRec)
      ).percentage
    }
    for (i in 0 until percentages.size - 1) {
      assertTrue(percentages[i] <= percentages[i + 1],
        "Expected percentage to be non-decreasing but got ${percentages[i]} > ${percentages[i + 1]} at phase ${phases[i]}")
    }
  }

  @Test
  fun `percentage never decreases across a whole task`() {
    val total = 3L
    val seen = mutableListOf<Int>()
    seen += toTaskProgress(iterationProgress(phase = IterationPhase.INIT, iteration = 0, total = total)).percentage
    for (i in 1..total) {
      seen += toTaskProgress(iterationProgress(phase = IterationPhase.PREPARE, iteration = i, total = total)).percentage
      for (received in 0..10) {
        seen += toTaskProgress(
          iterationProgress(phase = IterationPhase.FEDERATE, iteration = i, total = total, submRec = received)
        ).percentage
      }
      seen += toTaskProgress(iterationProgress(phase = IterationPhase.AGGREGATE, iteration = i, total = total)).percentage
      seen += toTaskProgress(iterationProgress(phase = IterationPhase.FINALIZE, iteration = i, total = total)).percentage
    }
    for (i in 0 until seen.size - 1) {
      assertTrue(seen[i] <= seen[i + 1], "percentage went backwards: ${seen[i]}% -> ${seen[i + 1]}% at index $i")
    }
    assertEquals(100, seen.last())
  }

  // --- totalIterations == 0 (client-driven, indeterminate): early return always gives 0 ---

  @Test
  fun `toTaskProgress with totalIterations 0 returns percentage 0 for all phases`() {
    // The early return fires before phase arithmetic, so phase does not matter.
    for (phase in IterationPhase.entries) {
      val result = toTaskProgress(iterationProgress(phase = phase, iteration = 1, total = 0))
      assertEquals(0, result.percentage) { "phase=$phase" }
    }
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
    submExp: Int = 10,
  ) = IterationProgress(
    iteration = iteration,
    totalIterations = total,
    phase = phase,
    submissionsReceived = submRec,
    submissionsExpected = submExp,
  )
}
