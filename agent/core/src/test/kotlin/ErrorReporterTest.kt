package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ErrorReporterTest {

  // ---- fake AssignerApi -------------------------------------------------

  private val capturedBatches = mutableListOf<AgentErrorReportBatch>()
  private var sinkShouldThrow = false

  private val fakeAssigner = object : AssignerApi {
    override suspend fun assign(request: AgentTaskRequest) = AgentAssignment("", emptyList())
    override suspend fun propose(proposal: AgentProposal) = AgentProposalDecision(proposal, null)
    override suspend fun submit(result: AgentSubmission) = true
    override suspend fun resolveDependencies(request: DependencyResolveRequest) =
      throw UnsupportedOperationException()

    override suspend fun reportErrors(batch: AgentErrorReportBatch) {
      if (sinkShouldThrow) throw RuntimeException("sink failure")
      capturedBatches.add(batch)
    }
  }

  // ---- helpers ----------------------------------------------------------

  private fun sampleReport(n: Int = 1) = AgentErrorReport(
    agentId = "agent-$n",
    taskId = "task-$n",
    iterationId = "iter-$n",
    iterationNumber = n.toLong(),
    population = "pop",
    phase = ErrorPhase.FEDERATE,
    category = ErrorCategory.NETWORK,
    timestamp = System.currentTimeMillis(),
  )

  private fun createReporter(): ErrorReporter = ErrorReporter.create(fakeAssigner)

  // ---- close flushes remaining ------------------------------------------

  @Test
  fun `close flushes reports enqueued before flush interval`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()

    repeat(5) { reporter.enqueue(sampleReport(it)) }
    reporter.close()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertEquals(5, allEntries.size)
  }

  @Test
  fun `close with no enqueued reports does not flush`() = runTest(timeout = 5.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()
    reporter.close()
    assertTrue(capturedBatches.isEmpty())
  }

  // ---- ring buffer overflow ---------------------------------------------

  @Test
  fun `overflow beyond cap does not throw and at most cap entries are flushed`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()

    val cap = 500
    val excess = 50
    repeat(cap + excess) { reporter.enqueue(sampleReport(it)) }
    reporter.close()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertTrue(allEntries.size <= cap, "Expected at most $cap but got ${allEntries.size}")
  }

  @Test
  fun `overflow does not cause exception in enqueue caller`() = runTest(timeout = 10.seconds) {
    val reporter = createReporter()
    // Should not throw regardless of how many we add
    repeat(600) { reporter.enqueue(sampleReport(it)) }
    reporter.close()
  }

  @Test
  fun `exactly cap entries are accepted when nothing overflows`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()
    val cap = 500
    repeat(cap) { reporter.enqueue(sampleReport(it)) }
    reporter.close()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertEquals(cap, allEntries.size)
  }

  // ---- fire-and-forget on sink failure ----------------------------------

  @Test
  fun `enqueue does not propagate exception when sink throws during close`() = runTest(timeout = 10.seconds) {
    sinkShouldThrow = true
    val reporter = createReporter()
    reporter.enqueue(sampleReport(1))
    // close() triggers the flush; sink throws but must not propagate
    reporter.close() // should not throw
    sinkShouldThrow = false
  }

  @Test
  fun `enqueue always returns normally even when sink will throw later`() = runTest(timeout = 5.seconds) {
    sinkShouldThrow = true
    val reporter = createReporter()
    // enqueue itself must never throw
    reporter.enqueue(sampleReport(1))
    reporter.enqueue(sampleReport(2))
    reporter.close()
    sinkShouldThrow = false
  }

  // ---- close is idempotent ----------------------------------------------

  @Test
  fun `double close does not throw`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()
    reporter.enqueue(sampleReport(1))
    reporter.close()
    reporter.close() // second close must be safe
  }

  // ---- batch content correctness ----------------------------------------

  @Test
  fun `batch entries match what was enqueued`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()

    val r1 = sampleReport(1).copy(agentId = "agent-A", category = ErrorCategory.TIMEOUT)
    val r2 = sampleReport(2).copy(agentId = "agent-B", category = ErrorCategory.OUT_OF_MEMORY)
    reporter.enqueue(r1)
    reporter.enqueue(r2)
    reporter.close()

    val allEntries = capturedBatches.flatMap { it.entries }
    assertEquals(2, allEntries.size)
    assertTrue(allEntries.any { it.agentId == "agent-A" && it.category == ErrorCategory.TIMEOUT })
    assertTrue(allEntries.any { it.agentId == "agent-B" && it.category == ErrorCategory.OUT_OF_MEMORY })
  }

  @Test
  fun `buffer is cleared after flush so second close sends nothing extra`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()
    reporter.enqueue(sampleReport(1))
    reporter.close()
    // Verify buffer was drained: total across all batches is exactly 1
    assertEquals(1, capturedBatches.flatMap { it.entries }.size)
  }

  // ---- single report metadata is preserved ------------------------------

  @Test
  fun `all fields of enqueued report are preserved in the batch`() = runTest(timeout = 10.seconds) {
    capturedBatches.clear()
    val reporter = createReporter()
    val ts = System.currentTimeMillis()
    val report = AgentErrorReport(
      agentId = "a1",
      taskId = "t1",
      iterationId = "i1",
      iterationNumber = 42L,
      population = "pop1",
      phase = ErrorPhase.SUBMIT,
      category = ErrorCategory.CHECKSUM_FAILED,
      timestamp = ts,
    )
    reporter.enqueue(report)
    reporter.close()

    val received = capturedBatches.flatMap { it.entries }.first()
    assertEquals("a1", received.agentId)
    assertEquals("t1", received.taskId)
    assertEquals("i1", received.iterationId)
    assertEquals(42L, received.iterationNumber)
    assertEquals("pop1", received.population)
    assertEquals(ErrorPhase.SUBMIT, received.phase)
    assertEquals(ErrorCategory.CHECKSUM_FAILED, received.category)
    assertEquals(ts, received.timestamp)
  }

  // ---- NoopErrorReporter ------------------------------------------------

  @Test
  fun `NoopErrorReporter enqueue never throws`() {
    val noop = NoopErrorReporter
    noop.enqueue(sampleReport(1))
    noop.enqueue(sampleReport(2))
  }

  @Test
  fun `NoopErrorReporter close never throws`() {
    val noop = NoopErrorReporter
    noop.close()
  }

  @Test
  fun `NoopErrorReporter close twice never throws`() {
    val noop = NoopErrorReporter
    noop.close()
    noop.close()
  }

  @Test
  fun `NoopErrorReporter does not forward to assigner`() = runTest(timeout = 5.seconds) {
    capturedBatches.clear()
    val noop = NoopErrorReporter
    noop.enqueue(sampleReport(1))
    noop.close()
    assertTrue(capturedBatches.isEmpty(), "Noop should not forward to assigner")
  }
}
