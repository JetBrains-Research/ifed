package org.jetbrains.ifed.engine.pytorch.agent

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

      // Libtorch cpuinfo library reads /proc/cpuinfo for CPU feature detection.
      // In sandboxed environments, /proc/cpuinfo may be empty or missing, causing
      // a SIGSEGV in the native code. Write a minimal cpuinfo if needed.
      ensureCpuinfo()

      val libFile = nativeLibDir.resolve("libpytorch_agent_bridge-${np.id}.${np.libExt}")
      // The bridge and libtorch .so files all have $ORIGIN (Linux) / @loader_path (macOS)
      // in RPATH, so dlopen resolves transitive deps from the same directory automatically.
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
      cacheDir: String,
    ): Int

    @JvmStatic
    private external fun nativeRunBuilderRecordByRecord(
      builderPath: String,
      baseDatasetPath: String,
      outputPath: String,
      generatorLimit: Long,
      device: String,
    ): Int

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
    cacheDir: String = "",
  ) {
    nativeTrain(modelPath, configPath, inputStatePath, datasetDir, outputStatePath, device, cacheDir)
  }

  fun runBuilderRecordByRecord(
    builderPtPath: String,
    baseDatasetPath: String,
    outputPath: String,
    generatorLimit: Long,
    device: String = "cpu",
  ) {
    nativeRunBuilderRecordByRecord(builderPtPath, baseDatasetPath, outputPath, generatorLimit, device)
  }
}
