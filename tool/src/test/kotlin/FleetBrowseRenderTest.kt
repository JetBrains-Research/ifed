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
        byEngine = mapOf("kotlin" to 4, "pytorch" to 2),
        byGpu = mapOf("gpu" to 2, "cpu" to 3),
        byOs = mapOf("linux" to 4, "darwin" to 1),
    )

    // ---- header line ------------------------------------------------------

    @Test
    fun `rendered header contains total available count`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        assertContains(lines.first(), "5")
    }

    @Test
    fun `rendered header contains available label`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val header = lines.first()
        assertTrue(header.contains("Available", ignoreCase = true), "Expected 'Available' in header, got: $header")
    }

    @Test
    fun `rendered header contains replicas reached and total`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val header = lines.first()
        assertContains(header, "3/3")
    }

    @Test
    fun `rendered header contains replicas label`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        assertContains(lines.first(), "replicas")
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
    fun `rendered lines include engine bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "kotlin")
        assertContains(all, "pytorch")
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
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val lines = renderFleet(FleetFilter(), empty)
        assertTrue(lines.isNotEmpty())
    }

    @Test
    fun `rendering empty snapshot shows zero in header`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val header = renderFleet(FleetFilter(), empty).first()
        assertContains(header, "0")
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
            byGpu = emptyMap(),
            byOs = emptyMap(),
        )
        val lines = renderFleet(FleetFilter(), empty)
        // only the header line — all sections are suppressed when counts empty
        assertEquals(1, lines.size)
    }
}
