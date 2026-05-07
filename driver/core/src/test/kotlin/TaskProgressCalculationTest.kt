package org.jetbrains.ifed.driver.core

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.serviceclient.WorkflowServiceStubs
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.IterationPhase
import org.jetbrains.ifed.driver.api.temporal.IterationProgress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource

/**
 * Percentage formula:
 *   totalWeight = 1 (init) + totalIterations * 5
 *   completedIterations = if INIT then 0 else (iteration - 1)
 *   currentPhaseWeight cumulative within iter:
 *     INIT/PREPARE -> 0.0
 *     FEDERATE     -> 1.0 + 2.0 * (submRec / submExp)   (1.0 if submExp == 0)
 *     AGGREGATE    -> 3.5
 *     FINALIZE     -> 5.0 if last iteration, 4.0 otherwise
 *   currentWeight = (if not INIT then 1 else 0) + completedIterations * 5 + currentPhaseWeight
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

  private fun progress(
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

  @ParameterizedTest(name = "{0} maps to IterationPhase.{0}")
  @EnumSource(IterationPhase::class)
  fun `phase is passed through`(phase: IterationPhase) {
    val iter = if (phase == IterationPhase.INIT) 0L else 1L
    assertEquals(phase, toTaskProgress(progress(phase, iter, 5)).phase)
  }

  @ParameterizedTest(name = "phase={0} iter={1}/{2} submRec={3}/{4} -> {5}%")
  @CsvSource(
    "INIT,      0, 5,  0,  0,  0",   // INIT always 0%
    "PREPARE,   1, 5,  0,  0,  3",   // 1/26
    "PREPARE,   3, 5,  0,  0, 42",   // (1+2*5)/26
    "FEDERATE,  1, 5,  3, 10, 10",   // (1+1.6)/26
    "FEDERATE,  1, 5,  0,  0,  7",   // submExp=0 -> base FEDERATE weight 1.0 -> 2/26
    "AGGREGATE, 1, 5,  0,  0, 17",   // (1+3.5)/26
    "FINALIZE,  5, 5,  0,  0,100",   // last iteration -> 5.0
    "FINALIZE,  1, 1,  0,  0,100",   // single-iteration task
  )
  fun `percentage matches formula`(
    phase: IterationPhase,
    iteration: Long,
    total: Long,
    submRec: Int,
    submExp: Int,
    expectedPct: Int,
  ) {
    assertEquals(expectedPct, toTaskProgress(progress(phase, iteration, total, submRec, submExp)).percentage)
  }

  @Test
  fun `bar advances on phase transitions and never exceeds 100`() {
    // FEDERATE start must visibly advance past PREPARE (cumulative 1.0 vs 0.0).
    val prepare = toTaskProgress(progress(IterationPhase.PREPARE, 1, 5)).percentage
    val federateStart = toTaskProgress(progress(IterationPhase.FEDERATE, 1, 5, submRec = 0, submExp = 10)).percentage
    val federateDone = toTaskProgress(progress(IterationPhase.FEDERATE, 1, 5, submRec = 10, submExp = 10)).percentage
    val aggregate = toTaskProgress(progress(IterationPhase.AGGREGATE, 1, 5)).percentage
    assertTrue(federateStart > prepare, "FEDERATE start ($federateStart%) must exceed PREPARE ($prepare%)")
    assertTrue(aggregate > federateDone, "AGGREGATE ($aggregate%) must exceed FEDERATE-complete ($federateDone%)")
    assertTrue(toTaskProgress(progress(IterationPhase.FINALIZE, 1, 1)).percentage <= 100)
    assertTrue(toTaskProgress(progress(IterationPhase.INIT, 0, 0)).percentage >= 0)
  }

  @Test
  fun `percentage is monotonically non-decreasing across phases in a single iteration`() {
    val phases = listOf(IterationPhase.PREPARE, IterationPhase.FEDERATE, IterationPhase.AGGREGATE, IterationPhase.FINALIZE)
    val percentages = phases.map { phase ->
      val (rec, exp) = if (phase == IterationPhase.FEDERATE) 5 to 10 else 0 to 0
      toTaskProgress(progress(phase, iteration = 2, total = 5, submRec = rec, submExp = exp)).percentage
    }
    for (i in 0 until percentages.size - 1) {
      assertTrue(
        percentages[i] <= percentages[i + 1],
        "Percentage decreased: ${phases[i]}=${percentages[i]} > ${phases[i + 1]}=${percentages[i + 1]}",
      )
    }
  }

  @Test
  fun `iteration metadata fields are passed through unchanged`() {
    val result = toTaskProgress(progress(IterationPhase.FEDERATE, 3, 10, submRec = 7, submExp = 12))
    assertEquals(3L, result.currentIteration)
    assertEquals(10L, result.totalIterations)
    assertEquals(7, result.submissionsReceived)
    assertEquals(12, result.submissionsExpected)
  }
}
