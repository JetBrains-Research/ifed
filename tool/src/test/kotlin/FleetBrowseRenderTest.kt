package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FleetBrowseRenderTest {

    private fun sampleSnapshot() = FleetSnapshot(
        totalAvailable = 5,
        replicasReached = 3,
        replicasTotal = 3,
        byPopulation = mapOf("us/east" to 3, "eu/west" to 2),
        byVersion = mapOf("1.4.0" to 5),
        byEngine = mapOf("kotlin" to 4, "pytorch:9f3a1c" to 2),
        byRuntimeVersion = mapOf("2.1.0" to 5),
        byGpu = mapOf("gpu" to 2, "cpu" to 3),
        byOs = mapOf("linux" to 4, "darwin" to 1),
    )

    // ---- header line ------------------------------------------------------

    @Test
    fun `rendered output shows total available count in TOTAL row`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val total = lines.first { it.contains("total") }
        assertContains(total, "5")
    }

    @Test
    fun `table rows are all the same width`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val widths = lines.map { it.length }.toSet()
        assertEquals(1, widths.size, "table not rectangular; widths=$widths lines=$lines")
    }

    // ---- breakdown sections -----------------------------------------------

    @Test
    fun `rendered lines include population bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "us/east")
        assertContains(all, "eu/west")
    }

    @Test
    fun `rendered lines include version bucket key`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "1.4.0")
    }

    @Test
    fun `rendered lines include engine bucket keys including pytorch bridge`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "kotlin")
        assertContains(all, "pytorch:9f3a1c")
    }

    @Test
    fun `rendered lines include gpu and cpu bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "gpu")
        assertContains(all, "cpu")
    }

    @Test
    fun `rendered lines include os bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "linux")
        assertContains(all, "darwin")
    }

    // ---- filter summary ---------------------------------------------------

    @Test
    fun `rendered header includes population filter when set`() {
        val filter = FleetFilter(population = "us/east")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "population=us/east")
    }

    @Test
    fun `rendered header includes version filter when set`() {
        val filter = FleetFilter(version = "1.4.*")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "version=1.4.*")
    }

    @Test
    fun `rendered header includes engine filter when set`() {
        val filter = FleetFilter(engine = ExecutionEngineType.PYTORCH)
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "engine=pytorch")
    }

    @Test
    fun `rendered header includes gpu filter when set`() {
        val filter = FleetFilter(gpu = true)
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "gpu=true")
    }

    @Test
    fun `rendered header includes os filter when set`() {
        val filter = FleetFilter(os = "linux")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "os=linux")
    }

    @Test
    fun `rendered header includes arch filter when set`() {
        val filter = FleetFilter(arch = "x86_64")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "arch=x86_64")
    }

    @Test
    fun `rendered header has no filter summary when all filters null`() {
        val header = renderFleet(FleetFilter(), sampleSnapshot()).first()
        assertFalse(header.contains("population="), "Unexpected filter summary: $header")
        assertFalse(header.contains("version="), "Unexpected filter summary: $header")
    }

    // ---- empty snapshot ---------------------------------------------------

    @Test
    fun `rendering empty snapshot does not throw`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = emptyMap(),
            byRuntimeVersion = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val lines = renderFleet(FleetFilter(), empty)
        assertTrue(lines.isNotEmpty())
    }

    @Test
    fun `rendering empty snapshot shows zero in TOTAL row`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = emptyMap(),
            byRuntimeVersion = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val total = renderFleet(FleetFilter(), empty).first { it.contains("total") }
        assertContains(total, "0")
    }

    @Test
    fun `rendering empty snapshot produces no breakdown section lines`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = emptyMap(),
            byRuntimeVersion = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val all = renderFleet(FleetFilter(), empty).joinToString("\n")
        val titles = listOf("population", "version", "engine", "gpu", "os")
        assertTrue(titles.none { all.contains(it) }, "Expected no section names for empty snapshot, got:\n$all")
    }

    // ---- heading style + replica warning ----------------------------------

    @Test
    fun `heading is bold when bold styling provided`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot()) { "<b>$it</b>" }
        val heading = lines.first { it.contains("value") }
        assertContains(heading, "<b>value")
    }

    @Test
    fun `dimension labels are bold when bold styling provided`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot()) { "<b>$it</b>" }
        assertContains(lines.first { it.contains("population") }, "<b>population")
        assertContains(lines.first { it.contains("total") }, "<b>total")
    }

    @Test
    fun `warns when not all replicas reached`() {
        val snap = sampleSnapshot().copy(replicasReached = 1, replicasTotal = 3)
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "warning")
        assertContains(all, "1/3")
    }

    @Test
    fun `no warning when all replicas reached`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertFalse(all.contains("warning"), "unexpected warning: $all")
    }

    // ---- runtime-version section and engine bridge rendering ---------------

    @Test
    fun `rendered lines include runtime-version bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "runtime-version")
        assertContains(all, "2.1.0")
    }

    @Test
    fun `rendered header folds bridge ids into the engine filter`() {
        val filter = FleetFilter(engine = ExecutionEngineType.PYTORCH, engineVersion = listOf("9f3a1c", "aabbcc"))
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "engine=pytorch:9f3a1c,pytorch:aabbcc")
    }

    @Test
    fun `rendered header includes runtime-version filter when set`() {
        val filter = FleetFilter(runtimeVersion = "2.*")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "runtime-version=2.*")
    }

    @Test
    fun `engine section shows pytorch bridge key and no separate engine-version dimension`() {
        val snap = FleetSnapshot(
            totalAvailable = 6,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = mapOf("kotlin" to 4, "pytorch:9f3a1c" to 2),
            byRuntimeVersion = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "pytorch:9f3a1c")
        assertFalse(all.contains("engine-version"), "no standalone engine-version dimension should appear")
    }

    @Test
    fun `runtime-version section absent when byRuntimeVersion is empty`() {
        val snap = sampleSnapshot().copy(byRuntimeVersion = emptyMap())
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertFalse(all.contains("runtime-version"), "runtime-version section should be absent for empty map")
    }
}
