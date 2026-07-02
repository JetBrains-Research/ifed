package org.jetbrains.ifed.meter.server

import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.meter.core.MeterBridge
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class EmbeddedPythonBridge(
  private val venvDir: String,
  private val pythonHome: String,
  private val libpythonPath: String?,
) : MeterBridge {
  private val log = LoggerFactory.getLogger(EmbeddedPythonBridge::class.java)

  private val loaded: Unit by lazy {
    val osArch = Platform.native
      ?: throw IllegalStateException("Unsupported platform for meter bridge: ${Platform.os}-${Platform.arch}")
    val resourcePath = "/libmeter_bridge-${osArch.id}.${osArch.libExt}"
    val stream = EmbeddedPythonBridge::class.java.getResourceAsStream(resourcePath)
      ?: throw IllegalStateException("meter bridge native library not found on classpath: $resourcePath")
    val tmpFile = Files.createTempFile("meter_bridge", ".${osArch.libExt}")
    tmpFile.toFile().deleteOnExit()
    stream.use { Files.copy(it, tmpFile, StandardCopyOption.REPLACE_EXISTING) }
    System.load(tmpFile.toString())
    log.info("Loaded meter bridge native library from {}", resourcePath)
    libpythonPath?.let {
      nativePreloadLibpython(it)
      log.info("Preloaded libpython from {}", it)
    }
    Unit
  }

  override fun push(contextJson: String) {
    loaded
    nativeInvoke(venvDir, pythonHome, "push", contextJson)
  }

  override fun finish(contextJson: String) {
    loaded
    nativeInvoke(venvDir, pythonHome, "finish", contextJson)
  }

  // Instance-method externals keep the JNI symbol as EmbeddedPythonBridge_native* (no Companion segment).
  private external fun nativePreloadLibpython(path: String): Int

  private external fun nativeInvoke(venvPath: String, pythonHome: String, funcName: String, contextJson: String)
}
