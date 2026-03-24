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

    suspend fun create(nativeLibDir: Path): LibtorchBridge? = withContext(Dispatchers.IO) {
      val np = Platform.native
      log.info("Platform detection: os=${Platform.os}, arch=${Platform.arch}, native=$np, nativeLibDir=$nativeLibDir")
      if (np == null) {
        log.warn("Unsupported platform for libtorch bridge: ${Platform.os}-${Platform.arch}")
        return@withContext null
      }

      // Libtorch's cpuinfo library reads /proc/cpuinfo for CPU feature detection.
      // In sandboxed environments, /proc/cpuinfo may be empty or missing, causing
      // a SIGSEGV in the native code. Write a minimal cpuinfo if needed.
      ensureCpuinfo()

      val libFile = nativeLibDir.resolve("libpytorch_agent_bridge-${np.id}.${np.libExt}")
      try {
        // Load transitive dependencies first — the dynamic linker won't find them
        // unless LD_LIBRARY_PATH is set, which may not survive sandbox isolation.
        val deps = listOf("libtorch_global_deps", "libc10", "libtorch_cpu", "libtorch")
        for (dep in deps) {
          val depFile = nativeLibDir.resolve("$dep.${np.libExt}")
          if (depFile.toFile().exists()) {
            System.load(depFile.toString())
          }
        }
        System.load(libFile.toString())
      } catch (e: Throwable) {
        log.warn("Failed to load libtorch bridge: $libFile — ${e.message}")
        return@withContext null
      }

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
      datasetPath: String,
      outputStatePath: String,
    ): Int

    @JvmStatic
    private external fun nativeRunBuilder(
      builderPath: String,
      outputPath: String,
      fieldNames: Array<String>,
      fieldDtypes: Array<String>,
      fieldShapes: Array<IntArray>,
      fieldData: Array<ByteArray>,
    ): Int

    @JvmStatic
    private external fun nativeRunBuilderFromFile(
      builderPath: String,
      baseDatasetPath: String,
      outputPath: String,
    ): Int
  }

  fun train(modelPath: String, configPath: String, inputStatePath: String, datasetPath: String, outputStatePath: String) {
    nativeTrain(modelPath, configPath, inputStatePath, datasetPath, outputStatePath)
  }

  fun runBuilderFromFile(builderPtPath: String, baseDatasetPath: String, outputPath: String) {
    nativeRunBuilderFromFile(builderPtPath, baseDatasetPath, outputPath)
  }
}
