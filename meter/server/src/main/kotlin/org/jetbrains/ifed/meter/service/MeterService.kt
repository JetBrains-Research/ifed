package org.jetbrains.ifed.meter.service

import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import io.temporal.worker.WorkerOptions
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.meter.api.temporal.Constants.Companion.METER_TASK_QUEUE
import org.jetbrains.ifed.meter.core.MetricsActivityImpl
import org.jetbrains.ifed.meter.core.MetricsBackend
import org.jetbrains.ifed.meter.core.StdoutMetricsBackend
import org.jetbrains.ifed.meter.core.TrackioMetricsBackend
import org.jetbrains.ifed.meter.server.EmbeddedPythonBridge
import org.slf4j.LoggerFactory
import java.nio.file.Path

class MeterService(private val ctx: MeterContext) : WorkerService(
  serviceName = "Meter",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = METER_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(MeterService::class.java)
) {
  private var activity: MetricsActivityImpl? = null

  override fun Application.httpRoutes() {
    routing {}
  }

  // bound concurrent bundle parses to cap heap
  override fun workerOptions(): WorkerOptions =
    WorkerOptions.newBuilder().setMaxConcurrentActivityExecutionSize(8).build()

  override fun temporalJobs(worker: Worker) {
    // trackio needs the embedded-CPython bridge; probe the venv for libpython (no trackio config -> stdout only)
    val trackio = ctx.trackioConfig?.let { config ->
      val venvDir = requireNotNull(ctx.venvDir) { "IFED_METER_VENV_DIR is required when trackio is configured" }
      val runtime = PythonRuntimeProbe.probe(Path.of(venvDir))
      val bridge = EmbeddedPythonBridge(venvDir, runtime.basePrefix.toString(), runtime.libpython.toString())
      TrackioMetricsBackend(bridge, config)
    }
    val impl = MetricsActivityImpl(buildBackends(trackio), ctx.tmpDir)
    activity = impl
    worker.registerActivitiesImplementations(impl)
  }

  override fun close() {
    activity?.close()
    super.close()
  }

  companion object {
    fun buildBackends(trackio: TrackioMetricsBackend?): Map<String, MetricsBackend> = buildMap {
      put("stdout", StdoutMetricsBackend())
      trackio?.let { put("trackio", it) }
    }
  }
}
