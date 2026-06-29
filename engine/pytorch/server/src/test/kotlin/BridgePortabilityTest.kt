package org.jetbrains.ifed.engine.pytorch.server

import org.jetbrains.ifed.common.std.NativePlatform
import org.jetbrains.ifed.common.std.Platform
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Regression test for the portable libpytorch_bridge build.
 *
 * The dylib/so must NOT carry a hard link to libpython (Python.framework or libpython*.so)
 * because the build flag `-undefined dynamic_lookup` (macOS) / `-Wl,--unresolved-symbols=ignore-in-shared-libs`
 * (Linux) is used instead of linking against the build host's Python. This ensures the
 * bridge binary is portable across Python installations.
 *
 * Each test method:
 * 1. Skips (via Assumptions) when not on the target platform.
 * 2. Skips when the native library resource is not present (e.g. CI without native build).
 * 3. Inspects the binary's dynamic-link table with the native platform tool and asserts
 *    the absence of any libpython reference.
 */
@Tag("pytorch")
class BridgePortabilityTest {

  /**
   * Locates the built dylib via the same classpath resource lookup as [PytorchServerBridge.setup].
   * Returns null if the resource is not present on the classpath (native build skipped).
   */
  private fun nativeLibResource(): Path? {
    val platform = Platform.native ?: return null
    val resourcePath = "/libpytorch_bridge-${platform.id}.${platform.libExt}"
    val url = PytorchServerBridge::class.java.getResource(resourcePath) ?: return null
    // The resource may be inside a JAR or a plain file on the build output classpath.
    // When running tests via Gradle the processResources task copies the dylib next to
    // the class files, so the URL scheme is "file:".
    if (url.protocol != "file") return null
    return Path.of(url.toURI())
  }

  // -------------------------------------------------------------------
  // macOS arm64
  // -------------------------------------------------------------------

  /**
   * On macOS arm64, `otool -L` must list NO dependency on Python.framework or libpython.
   *
   * The portability invariant: the dylib must carry only system libraries
   * (/usr/lib/libc++, /usr/lib/libSystem) in its LC_LOAD_DYLIB table.
   */
  @Test
  fun `dylib on osx-aarch64 has no Python framework dependency in otool output`() {
    assumeTrue(
      Platform.native == NativePlatform.OSX_AARCH64,
      "Test is only meaningful on osx-aarch64"
    )

    val libPath = nativeLibResource()
    assumeTrue(libPath != null, "libpytorch_bridge-osx-aarch64.dylib not found on classpath — native build skipped")
    requireNotNull(libPath)

    val process = ProcessBuilder("otool", "-L", libPath.toString())
      .redirectErrorStream(true)
      .start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()

    check(exitCode == 0) { "otool -L failed (exit=$exitCode):\n$output" }

    // Each load-dylib entry is on its own line. We look for any mention of Python.
    val pythonLinkPattern = Regex("""Python\.framework|libpython|/Python$""", RegexOption.MULTILINE)
    val matchingLines = output.lines().filter { pythonLinkPattern.containsMatchIn(it) }

    assert(matchingLines.isEmpty()) {
      "libpytorch_bridge-osx-aarch64.dylib must NOT link Python.framework or libpython, " +
        "but otool -L found:\n${matchingLines.joinToString("\n")}\n\nFull otool output:\n$output"
    }
  }

  // -------------------------------------------------------------------
  // Linux x86_64
  // -------------------------------------------------------------------

  /**
   * On Linux x86_64, `readelf -d` must list NO NEEDED entry for libpython.
   *
   * The portability invariant: `-Wl,--unresolved-symbols=ignore-in-shared-libs` leaves
   * Python symbols unresolved at link time; libpython must NOT appear in the .dynamic section.
   */
  @Test
  fun `so on linux-x86_64 has no libpython NEEDED entry in readelf output`() {
    assumeTrue(
      Platform.native == NativePlatform.LINUX_X86_64,
      "Test is only meaningful on linux-x86_64"
    )

    val libPath = nativeLibResource()
    assumeTrue(libPath != null, "libpytorch_bridge-linux-x86_64.so not found on classpath — native build skipped")
    requireNotNull(libPath)

    assertNoLibpythonNeeded(libPath, "linux-x86_64")
  }

  // -------------------------------------------------------------------
  // Linux arm64
  // -------------------------------------------------------------------

  /**
   * On Linux aarch64, `readelf -d` must list NO NEEDED entry for libpython.
   */
  @Test
  fun `so on linux-aarch64 has no libpython NEEDED entry in readelf output`() {
    assumeTrue(
      Platform.native == NativePlatform.LINUX_AARCH64,
      "Test is only meaningful on linux-aarch64"
    )

    val libPath = nativeLibResource()
    assumeTrue(libPath != null, "libpytorch_bridge-linux-aarch64.so not found on classpath — native build skipped")
    requireNotNull(libPath)

    assertNoLibpythonNeeded(libPath, "linux-aarch64")
  }

  // -------------------------------------------------------------------
  // Shared helper
  // -------------------------------------------------------------------

  private fun assertNoLibpythonNeeded(libPath: Path, platformLabel: String) {
    val process = ProcessBuilder("readelf", "-d", libPath.toString())
      .redirectErrorStream(true)
      .start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()

    check(exitCode == 0) { "readelf -d failed (exit=$exitCode):\n$output" }

    // NEEDED lines look like: 0x0000000000000001 (NEEDED)  Shared library: [libpython3.11.so.1.0]
    val neededPattern = Regex("""NEEDED.*libpython""", RegexOption.IGNORE_CASE)
    val matchingLines = output.lines().filter { neededPattern.containsMatchIn(it) }

    assert(matchingLines.isEmpty()) {
      "libpytorch_bridge-$platformLabel.so must NOT have a NEEDED entry for libpython, " +
        "but readelf -d found:\n${matchingLines.joinToString("\n")}\n\nFull readelf output:\n$output"
    }
  }
}
