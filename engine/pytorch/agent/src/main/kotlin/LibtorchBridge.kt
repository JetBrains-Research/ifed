package org.jetbrains.ifed.engine.pytorch.agent

import org.jetbrains.ifed.engine.api.common.*
import java.util.function.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.Platform
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

class LibtorchBridge private constructor() {
  companion object {
    private val log = LoggerFactory.getLogger(LibtorchBridge::class.java)

    suspend fun create(nativeLibDir: Path): LibtorchBridge = withContext(Dispatchers.IO) {
      val np = Platform.native
      log.info("Platform detection: os=${Platform.os}, arch=${Platform.arch}, native=$np, nativeLibDir=$nativeLibDir")
      requireNotNull(np) { "Unsupported platform: ${Platform.os}-${Platform.arch}" }

      // libtorch's cpuinfo SIGSEGVs on a missing/empty /proc/cpuinfo in some sandboxes.
      ensureCpuinfo()

      val libFile = nativeLibDir.resolve("libpytorch_agent_bridge-${np.id}.${np.libExt}") // todo: rename to pytorch_agent_jni
      // RPATH ($ORIGIN / @loader_path) resolves transitive libtorch deps from this dir.
      System.load(libFile.toString())

      log.info("Loaded libtorch bridge from: $libFile")
      LibtorchBridge()
    }

    private fun ensureCpuinfo() {
      val cpuinfo = Path.of("/proc/cpuinfo")
      try {
        val content = if (Files.exists(cpuinfo)) Files.readString(cpuinfo) else ""
        if (content.isBlank() || !content.contains("processor")) {
          log.info("Writing synthetic /proc/cpuinfo for libtorch compatibility")
          Files.writeString(cpuinfo, "processor\t: 0\nvendor_id\t: GenuineIntel\ncpu family\t: 6\nmodel name\t: CPU\nflags\t\t: fpu sse sse2\n\n")
        }
      } catch (e: Exception) {
        log.debug("Could not ensure /proc/cpuinfo: ${e.message}")
      }
    }

    @JvmStatic
    private external fun nativeTrain(
      modelPath: String,
      configPath: String,
      inputStatePath: String,
      datasetDir: String,
      outputStatePath: String,
      device: String,
      observer: Consumer<String>,
    ): String?

    @JvmStatic
    private external fun nativeFailureContext(): String

    @JvmStatic
    private external fun nativeGpuDevice(): String

    @JvmStatic
    private external fun nativeGpuDeviceName(): String
  }

  fun isGpuAvailable(): Boolean = detectDevice() != "cpu"

  fun gpuDeviceName(): String = nativeGpuDeviceName()

  /** Returns "cuda" if CUDA is available, "mps" if MPS is available, "cpu" otherwise. */
  fun detectDevice(): String = nativeGpuDevice()

  fun train(
    modelPath: String,
    configPath: String,
    inputStatePath: String,
    datasetDir: String,
    outputStatePath: String,
    device: String = "cpu",
  ) {
    var stage = ExecutionStage.UNKNOWN
    val reason = nativeTrain(modelPath, configPath, inputStatePath, datasetDir, outputStatePath, device, Consumer {
      stage = ExecutionStage.entries.find { stage -> stage.name == it } ?: ExecutionStage.UNKNOWN
      ExecutionProgress.report(stage)
    })
    if (reason != null) {
      throw ExecutionFailure(FailureReason.entries.find { it.name == reason } ?: FailureReason.UNKNOWN, stage,
        context = decodeFailureContext(nativeFailureContext()))
    }
  }
}
