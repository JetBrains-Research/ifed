package org.jetbrains.ifed.meter.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.meter.core.TrackioBackendConfig
import org.jetbrains.ifed.meter.core.TrackioMetricsBackend
import org.jetbrains.ifed.meter.server.EmbeddedPythonBridge
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

private val WRITE_TOKEN = System.getenv("TRACKIO_WRITE_TOKEN") ?: "ifed-meter-test-token"

@Tag("trackio")
class TrackioNativePushIntegrationTest {

  companion object {
    private lateinit var bridge: EmbeddedPythonBridge
    private lateinit var venvDir: Path
    private var serverPort: Int = 0
    private lateinit var trackioDir: Path
    private lateinit var serverProcess: Process

    @JvmStatic
    @BeforeAll
    fun setup() {
      venvDir = Path.of(requireNotNull(System.getProperty("meter.test.venv")) {
        "meter.test.venv system property not set — run under -Pifed.tier=huge"
      })
      val runtime = PythonRuntimeProbe.probe(venvDir)
      bridge = EmbeddedPythonBridge(
        venvDir = venvDir.toString(),
        pythonHome = runtime.basePrefix.toString(),
        libpythonPath = runtime.libpython.toString(),
      )
      serverPort = freePort()
      trackioDir = Files.createTempDirectory("trackio-e2e-")
      serverProcess = spawnTrackioServer(serverPort, trackioDir)
      pollUntilUp(serverPort)
    }

    @JvmStatic
    @AfterAll
    fun teardown() {
      serverProcess.destroy()
      if (serverProcess.waitFor(10, java.util.concurrent.TimeUnit.SECONDS).not()) {
        serverProcess.destroyForcibly()
      }
    }

    private fun freePort(): Int =
      ServerSocket(0).use { it.localPort }

    private fun spawnTrackioServer(port: Int, dataDir: Path): Process {
      val python = venvDir.resolve("bin/python").toString()
      val script = "import trackio; trackio.show(open_browser=False, block_thread=True, host='127.0.0.1', server_port=$port)"
      return ProcessBuilder(python, "-c", script)
        .apply {
          environment()["TRACKIO_DIR"] = dataDir.toAbsolutePath().toString()
          environment()["TRACKIO_WRITE_TOKEN"] = WRITE_TOKEN
        }
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    }

    private fun pollUntilUp(port: Int) {
      // 240 × 250ms = 60s — same bound as conftest.py.
      repeat(240) { attempt ->
        if (serverProcess.isAlive.not()) error("trackio server exited during startup")
        try {
          val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
          conn.connectTimeout = 3_000
          conn.readTimeout = 3_000
          if (conn.responseCode == 200) return
        } catch (_: Exception) {}
        Thread.sleep(250)
      }
      error("trackio server did not become healthy within 60s on port $port")
    }
  }

  @Test
  fun `native push delivers scalars to trackio sqlite`(@TempDir bundleDir: Path) {
    val bundlePath = bundleDir.resolve("metrics.json")
    bundlePath.toFile().writeText("""{"scalars":{"loss":0.5},"histograms":{}}""")

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("proj", "run-1", 0L, "aggregate", bundlePath)

    // Poll for async sqlite flush; 20 × 500ms = 10s matches conftest.py timeout.
    val row = pollForRow(project = "proj", runName = "run-1", step = 0L, timeoutMs = 10_000)
    checkNotNull(row) { "No row for run-1/step=0 in ${trackioDir}/proj.db after 10s" }

    val mapper = jacksonObjectMapper()
    val metrics = mapper.readTree(row.metricsJson)
    assertEquals(0.5, metrics.get("loss").doubleValue(), 1e-9)
  }

  private data class MetricsRow(val runName: String, val step: Long, val metricsJson: String)

  private fun pollForRow(project: String, runName: String, step: Long, timeoutMs: Long): MetricsRow? {
    val dbPath = trackioDir.resolve("$project.db")
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (dbPath.toFile().exists()) {
        val row = readRow(dbPath, runName, step)
        if (row != null) return row
      }
      Thread.sleep(500)
    }
    return readRow(dbPath, runName, step)
  }

  private fun readRow(dbPath: Path, runName: String, step: Long): MetricsRow? {
    DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { conn ->
      conn.prepareStatement(
        "SELECT run_name, step, metrics FROM metrics WHERE run_name = ? AND step = ? ORDER BY id LIMIT 1"
      ).use { stmt ->
        stmt.setString(1, runName)
        stmt.setLong(2, step)
        val rs = stmt.executeQuery()
        if (!rs.next()) return null
        return MetricsRow(
          runName = rs.getString("run_name"),
          step = rs.getLong("step"),
          metricsJson = rs.getString("metrics"),
        )
      }
    }
  }

  @Test
  fun `native finish flushes push data and leaves the row in sqlite`(@TempDir bundleDir: Path) {
    val bundlePath = bundleDir.resolve("metrics.json")
    bundlePath.toFile().writeText("""{"scalars":{"accuracy":0.95},"histograms":{}}""")

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("finishproj", "finish-run-1", 0L, "aggregate", bundlePath)

    val rowBeforeFinish = pollForRow(
      project = "finishproj",
      runName = "finish-run-1",
      step = 0L,
      timeoutMs = 10_000,
    )
    checkNotNull(rowBeforeFinish) { "push did not land before finish; row absent in sqlite" }

    backend.finish("finishproj", "finish-run-1")

    val rowAfterFinish = pollForRow(
      project = "finishproj",
      runName = "finish-run-1",
      step = 0L,
      timeoutMs = 5_000,
    )
    checkNotNull(rowAfterFinish) { "row absent after finish — finish must not delete metrics" }

    val mapper = jacksonObjectMapper()
    val metrics = mapper.readTree(rowAfterFinish.metricsJson)
    assertEquals(0.95, metrics.get("accuracy").doubleValue(), 1e-9)
  }

  @Test
  fun `scalar and histogram in one bundle renders histogram with index edges in sqlite`(@TempDir bundleDir: Path) {
    val bundlePath = bundleDir.resolve("metrics.json")
    bundlePath.toFile().writeText(
      """{"scalars":{"loss":0.5},"histograms":{"grad":[1.0,2.0,3.0]}}"""
    )

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("histproj", "hist-run-1", 0L, "aggregate", bundlePath)

    val row = pollForRow(project = "histproj", runName = "hist-run-1", step = 0L, timeoutMs = 10_000)
    checkNotNull(row) { "No row for hist-run-1/step=0 in ${trackioDir}/histproj.db after 10s" }

    val mapper = jacksonObjectMapper()
    val metrics = mapper.readTree(row.metricsJson)

    assertEquals(0.5, metrics.get("loss").doubleValue(), 1e-9)

    val hist = metrics.get("grad")
    checkNotNull(hist) { "histogram key 'grad' absent from metrics row" }
    assertEquals("trackio.histogram", hist.get("_type").textValue())

    val values = hist.get("values")
    checkNotNull(values) { "'values' field absent in trackio.histogram" }
    assertEquals(3, values.size())
    assertEquals(1.0, values.get(0).doubleValue(), 1e-9)
    assertEquals(2.0, values.get(1).doubleValue(), 1e-9)
    assertEquals(3.0, values.get(2).doubleValue(), 1e-9)

    val bins = hist.get("bins")
    checkNotNull(bins) { "'bins' field absent in trackio.histogram" }
    assertEquals(values.size() + 1, bins.size())
    for (i in 0..3) {
      assertEquals(i.toDouble(), bins.get(i).doubleValue(), 1e-9)
    }
  }

  @Test
  fun `histogram with real edges uses provided bins not index fallback`(@TempDir bundleDir: Path) {
    val bundlePath = bundleDir.resolve("metrics.json")
    bundlePath.toFile().writeText(
      """{"scalars":{"loss":0.5},"histograms":{"roc":[1.0,2.0,3.0]},"histogram_edges":{"roc":[0.0,0.25,0.5,1.0]}}"""
    )

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("realedgesproj", "realedges-run-1", 0L, "aggregate", bundlePath)

    val row = pollForRow(project = "realedgesproj", runName = "realedges-run-1", step = 0L, timeoutMs = 10_000)
    checkNotNull(row) { "No row for realedges-run-1/step=0 in ${trackioDir}/realedgesproj.db after 10s" }

    val mapper = jacksonObjectMapper()
    val metrics = mapper.readTree(row.metricsJson)

    val hist = metrics.get("roc")
    checkNotNull(hist) { "histogram key 'roc' absent from metrics row" }
    assertEquals("trackio.histogram", hist.get("_type").textValue())

    val values = hist.get("values")
    checkNotNull(values) { "'values' field absent in trackio.histogram" }
    assertEquals(3, values.size())
    assertEquals(1.0, values.get(0).doubleValue(), 1e-9)
    assertEquals(2.0, values.get(1).doubleValue(), 1e-9)
    assertEquals(3.0, values.get(2).doubleValue(), 1e-9)

    val bins = hist.get("bins")
    checkNotNull(bins) { "'bins' field absent in trackio.histogram" }
    assertEquals(values.size() + 1, bins.size())
    val expectedEdges = listOf(0.0, 0.25, 0.5, 1.0)
    for (i in expectedEdges.indices) {
      assertEquals(expectedEdges[i], bins.get(i).doubleValue(), 1e-9,
        "bins[$i] should be real edge ${expectedEdges[i]}, not index fallback $i")
    }
  }

  @Test
  fun `native finish then push to same run succeeds (resume=allow roundtrip)`(@TempDir bundleDir: Path) {
    val bundlePath = bundleDir.resolve("metrics.json")
    bundlePath.toFile().writeText("""{"scalars":{"loss":0.42},"histograms":{}}""")

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("resumeproj", "resume-run-1", 0L, "aggregate", bundlePath)
    pollForRow(project = "resumeproj", runName = "resume-run-1", step = 0L, timeoutMs = 10_000)
      ?: error("step 0 did not land before finish")

    backend.finish("resumeproj", "resume-run-1")

    val bundlePath2 = bundleDir.resolve("metrics2.json")
    bundlePath2.toFile().writeText("""{"scalars":{"loss":0.31},"histograms":{}}""")
    backend.push("resumeproj", "resume-run-1", 1L, "aggregate", bundlePath2)

    val row1 = pollForRow(project = "resumeproj", runName = "resume-run-1", step = 1L, timeoutMs = 10_000)
    checkNotNull(row1) { "step 1 after finish+resume did not land in sqlite" }

    val mapper = jacksonObjectMapper()
    assertEquals(0.31, mapper.readTree(row1.metricsJson).get("loss").doubleValue(), 1e-9)
  }

  @Test
  fun `native distinct slots at same step both land in sqlite`(@TempDir bundleDir: Path) {
    val prep = bundleDir.resolve("prep.json")
    prep.toFile().writeText("""{"scalars":{"prep":1.0},"histograms":{}}""")
    val agg = bundleDir.resolve("agg.json")
    agg.toFile().writeText("""{"scalars":{"agg":2.0},"histograms":{}}""")

    val backend = TrackioMetricsBackend(
      bridge = bridge,
      config = TrackioBackendConfig(
        spaceId = null,
        serverUrl = "http://127.0.0.1:$serverPort",
        allowedHosts = setOf("127.0.0.1"),
      ),
    )

    backend.push("slotproj", "slot-run-1", 0L, "prepare", prep)
    backend.push("slotproj", "slot-run-1", 0L, "aggregate", agg)

    val mapper = jacksonObjectMapper()
    val deadline = System.currentTimeMillis() + 10_000
    var keys = emptySet<String>()
    while (System.currentTimeMillis() < deadline) {
      keys = readAllMetricKeysAtStep("slotproj", "slot-run-1", 0L, mapper)
      if (keys.containsAll(setOf("prep", "agg"))) break
      Thread.sleep(500)
    }
    // Both phases' metrics must survive at the same step (retry-dedup is keyed on (step, slot)).
    assertEquals(setOf("prep", "agg"), keys)
  }

  private fun readAllMetricKeysAtStep(project: String, runName: String, step: Long, mapper: com.fasterxml.jackson.databind.ObjectMapper): Set<String> {
    val dbPath = trackioDir.resolve("$project.db")
    if (!dbPath.toFile().exists()) return emptySet()
    val keys = mutableSetOf<String>()
    DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { conn ->
      conn.prepareStatement(
        "SELECT metrics FROM metrics WHERE run_name = ? AND step = ?"
      ).use { stmt ->
        stmt.setString(1, runName)
        stmt.setLong(2, step)
        val rs = stmt.executeQuery()
        while (rs.next()) {
          mapper.readTree(rs.getString("metrics")).fieldNames().forEach { keys.add(it) }
        }
      }
    }
    return keys
  }
}
