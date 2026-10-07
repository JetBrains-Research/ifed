import org.gradle.internal.os.OperatingSystem
import buildsrc.convention.PytorchDependencies
import buildsrc.convention.BridgeAbiLock
import java.security.MessageDigest
import java.io.ByteArrayOutputStream

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val cppSrc = layout.projectDirectory.dir("src/main/cpp")
val tokenizerRustSources = fileTree("src/main/rust") {
  include("Cargo.toml", "Cargo.lock", "src/**/*.rs")
}
val nativeOutDir = layout.buildDirectory.dir("native-libs")
val preparedNativeDir = providers.gradleProperty("ifed.prebuiltNativeDir")
  .orElse(providers.environmentVariable("IFED_PREBUILT_NATIVE_DIR")).orNull?.takeIf { it.isNotBlank() }

val os: OperatingSystem = OperatingSystem.current()
val arch: String = System.getProperty("os.arch")

// Pre-built libtorch is glibc-only; Linux aarch64 has no official CPU build.
// LIBTORCH_VARIANT: "cpu" (default) or "cuda" (CUDA 12.6, Linux x86_64 only).
val libtorchVariant: String = (findProperty("libtorchVariant") as? String)
  ?: System.getenv("LIBTORCH_VARIANT")
  ?: "cpu"

val libtorchVersion = PytorchDependencies.version(rootDir)

// Outside build/, so `clean` keeps it and CI can cache it; version-scoped so a bump re-downloads.
val libtorchHome: String = System.getenv("IFED_LIBTORCH_DIR")?.takeIf { it.isNotBlank() }
  ?: File(gradle.gradleUserHomeDir, "ifed-libtorch/$libtorchVersion-$libtorchVariant").absolutePath
val libtorchDir: Provider<Directory> = layout.dir(provider { File(libtorchHome) })

val libtorchUrlMacAarch64 = "https://download.pytorch.org/libtorch/cpu/libtorch-macos-arm64-$libtorchVersion.zip"
val libtorchUrlLinuxX86Cpu = "https://download.pytorch.org/libtorch/cpu/libtorch-shared-with-deps-$libtorchVersion%2Bcpu.zip"
val libtorchUrlLinuxX86Cuda = "https://download.pytorch.org/libtorch/cu126/libtorch-shared-with-deps-$libtorchVersion%2Bcu126.zip"

val libtorchUrlLinuxX86 = if (libtorchVariant == "cuda") libtorchUrlLinuxX86Cuda else libtorchUrlLinuxX86Cpu

// Hashed for bridge-version (sorted for determinism inside the task).
val allLibtorchUrls = listOf(libtorchUrlMacAarch64, libtorchUrlLinuxX86Cpu, libtorchUrlLinuxX86Cuda)

val libtorchUrl: String? = when {
  os.isMacOsX && arch == "aarch64" -> libtorchUrlMacAarch64
  os.isLinux && (arch == "amd64" || arch == "x86_64") -> libtorchUrlLinuxX86
  else -> null
}

@UntrackedTask(because = "Uses marker file for up-to-date check")
abstract class DownloadLibtorchTask : DefaultTask() {
  @get:Input
  abstract val url: Property<String>

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @get:Inject
  abstract val execOps: ExecOperations

  @TaskAction
  fun download() {
    val outDir = outputDir.get().asFile
    val markerFile = File(outDir, ".downloaded")
    // the marker records which url it holds, so a version bump re-downloads
    if (markerFile.takeIf { it.exists() }?.readText()?.trim() == url.get()) return
    // `unzip -o` merges, so a leftover tree from another version would survive alongside
    outDir.deleteRecursively()
    outDir.mkdirs()
    val zipFile = File(outDir, "libtorch.zip")
    logger.lifecycle("Downloading libtorch...")
    execOps.exec {
      commandLine("curl", "-fSL", "-o", zipFile.absolutePath, url.get())
    }
    logger.lifecycle("Extracting libtorch...")
    execOps.exec {
      commandLine("unzip", "-q", "-o", zipFile.absolutePath, "-d", outDir.absolutePath)
    }
    zipFile.delete()
    markerFile.writeText(url.get())
  }
}

@UntrackedTask(because = "CMake manages its own caching")
abstract class CmakeBuildTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:Input
  abstract val cmakeListsDir: Property<String>

  @get:Input
  abstract val prefixPath: Property<String>

  @get:Input
  abstract val cmakeBuildPath: Property<String>

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @get:Inject
  abstract val execOps: ExecOperations

  @TaskAction
  fun build() {
    val buildDir = File(cmakeBuildPath.get())
    val outDir = outputDir.get().asFile
    buildDir.mkdirs()
    outDir.mkdirs()
    execOps.exec {
      commandLine(
        "cmake",
        "-B", buildDir.absolutePath,
        "-S", cmakeListsDir.get(),
        "-DCMAKE_PREFIX_PATH=${prefixPath.get()}",
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${outDir.absolutePath}",
        "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY=${outDir.absolutePath}",
      )
    }
    val jobs = System.getenv("IFED_CMAKE_JOBS")?.takeIf { it.isNotBlank() }
    execOps.exec {
      commandLine(buildList {
        addAll(listOf("cmake", "--build", buildDir.absolutePath, "--config", "Release", "-j"))
        if (jobs != null) add(jobs)
      })
    }
  }
}

@UntrackedTask(because = "Patches rpaths after copy")
abstract class CopyAndPatchLibtorchTask : DefaultTask() {
  @get:InputDirectory
  abstract val libtorchLibDir: DirectoryProperty
  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty
  @get:Inject
  abstract val execOps: ExecOperations

  @TaskAction
  fun copyAndPatch() {
    val outDir = outputDir.get().asFile
    val srcDir = libtorchLibDir.get().asFile
    val isMac = OperatingSystem.current().isMacOsX
    val ext = if (isMac) "dylib" else "so"

    // Match versioned shared libs (e.g. libgomp-98b21ff3.so.1).
    val libPattern = Regex(".*\\.$ext(\\.[0-9]+)*$")
    // Skip libtorch_python plus the test fixtures / optional backends (NNAPI, AOTInductor,
    // shm) the agent never loads — it runs TorchScript through torch/torch_cpu/c10 only.
    val skip = Regex("python|_test\\.|backend_with_compiler|nnapi_backend|aoti_custom_ops|libshm")
    val srcLibs = srcDir.listFiles()
      ?.filter { it.name.matches(libPattern) && !skip.containsMatchIn(it.name) }
      .orEmpty()

    // A copy alone merges, so a lib this libtorch no longer ships would survive from the last
    // one. cmakeBuild writes the bridge into the same dir, so only libtorch's own libs go.
    val fromLibtorch = srcLibs.map { it.name }.toSet()
    outDir.listFiles()
      ?.filter { it.name.matches(libPattern) && it.name !in fromLibtorch }
      ?.filterNot { it.name.startsWith("libpytorch_agent_bridge") }
      ?.forEach { it.delete() }

    srcLibs
      .forEach { src ->
        val dest = File(outDir, src.name)
        src.copyTo(dest, overwrite = true)
        if (isMac) {
          val loadCommands = ByteArrayOutputStream()
          execOps.exec {
            commandLine("otool", "-l", dest.absolutePath)
            standardOutput = loadCommands
          }
          val commands = loadCommands.toString(Charsets.UTF_8.name())
          if (!Regex("(?m)^\\s*path @loader_path \\(offset ").containsMatchIn(commands)) {
            execOps.exec {
              commandLine("install_name_tool", "-add_rpath", "@loader_path", dest.absolutePath)
            }
          }
          // Older libtorch releases link libomp to PyTorch's build host.
          if (Regex("(?m)^\\s*name /opt/llvm-openmp/lib/libomp\\.dylib \\(offset ").containsMatchIn(commands)) {
            execOps.exec {
              commandLine(
                "install_name_tool", "-change",
                "/opt/llvm-openmp/lib/libomp.dylib", "@loader_path/libomp.dylib",
                dest.absolutePath,
              )
            }
          }
          // macOS rejects unsigned/invalid-signed dylibs.
          execOps.exec {
            commandLine("codesign", "--force", "--sign", "-", dest.absolutePath)
          }
        }
      }
  }
}

val downloadLibtorch = if (libtorchUrl != null && preparedNativeDir == null) {
  tasks.register<DownloadLibtorchTask>("downloadLibtorch") {
    url = libtorchUrl
    outputDir = libtorchDir
  }
} else null

val cmakeBuild = if (downloadLibtorch != null) {
  tasks.register<CmakeBuildTask>("cmakeBuild") {
    dependsOn(downloadLibtorch)
    inputs.files(tokenizerRustSources).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("CMakeLists.txt"))
    sourceDir = cppSrc
    cmakeListsDir = layout.projectDirectory.asFile.absolutePath
    prefixPath = File(libtorchDir.get().asFile, "libtorch").absolutePath
    cmakeBuildPath = layout.buildDirectory.dir("cmake-build").get().asFile.absolutePath
    outputDir = nativeOutDir
  }
} else null

val copyLibtorchDeps = if (preparedNativeDir != null) {
  val prepared = rootProject.file(preparedNativeDir)
  require(prepared.canonicalFile != nativeOutDir.get().asFile.canonicalFile) {
    "Prepared native libraries must be outside the native-libs output directory"
  }
  val seededVersionFile = providers.environmentVariable("IFED_PREBUILT_NATIVE_VERSION_FILE").orNull
  val verify = tasks.register<Exec>("verifyPreparedNative") {
    workingDir(rootProject.layout.projectDirectory)
    if (seededVersionFile != null) {
      require(libtorchVariant == "cpu") { "Seeded Hive bridges support only the CPU variant" }
      dependsOn("computeBridgeVersion")
      inputs.dir(prepared)
      inputs.file(seededVersionFile)
      inputs.file(layout.buildDirectory.file("generated-resources/bridge-version.txt"))
      commandLine("python3", "script/native/hive-bridge.py", "verify", prepared.absolutePath,
        seededVersionFile, layout.buildDirectory.file("generated-resources/bridge-version.txt").get().asFile.absolutePath)
    } else {
      val fingerprint = providers.environmentVariable("IFED_NATIVE_FINGERPRINT").getOrElse("")
      require(fingerprint.matches(Regex("[0-9a-f]{64}"))) {
        "IFED_NATIVE_FINGERPRINT is required when using prepared native libraries"
      }
      environment("LIBTORCH_VARIANT", libtorchVariant)
      commandLine("python3", "script/ci/native-bridge.py", "verify", prepared.absolutePath,
        "--fingerprint", fingerprint)
    }
  }
  tasks.register<Sync>("copyLibtorchDeps") {
    dependsOn(verify)
    from(prepared)
    into(nativeOutDir)
  }
} else if (cmakeBuild != null) {
  tasks.register<CopyAndPatchLibtorchTask>("copyLibtorchDeps") {
    dependsOn(cmakeBuild)
    libtorchLibDir = layout.dir(provider { File(libtorchDir.get().asFile, "libtorch/lib") })
    outputDir = nativeOutDir
  }
} else {
  // No prebuilt libtorch for this platform (e.g. linux-aarch64): the agent
  // downloads the bridge at runtime, so this is a no-op the consumers can still depend on.
  tasks.register("copyLibtorchDeps")
}

// Native sources, dependency locks, CMake, and libtorch URLs determine the bridge version.
abstract class ComputeBridgeVersionTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val dependencySources: ConfigurableFileCollection

  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val cmakeListsFile: RegularFileProperty

  @get:Input
  abstract val libtorchUrls: ListProperty<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun compute() {
    val digest = MessageDigest.getInstance("SHA-256")
    val srcDir = sourceDir.get().asFile
    srcDir.walkTopDown()
      .filter { it.isFile }
      .sortedBy { it.relativeTo(srcDir).path }
      .forEach { digest.update(it.readBytes()) }
    dependencySources.files.sortedBy { it.invariantSeparatorsPath }.forEach { digest.update(it.readBytes()) }
    digest.update(cmakeListsFile.get().asFile.readBytes())
    libtorchUrls.get().sorted().forEach { digest.update(it.toByteArray()) }
    val full = digest.digest().joinToString("") { b -> "%02x".format(b) }
    val hash = full.substring(0, 8)
    val out = outputFile.get().asFile
    out.parentFile.mkdirs()
    out.writeText(hash)
  }
}

// Deployment and dependency resolution share this native source fingerprint.
val computeBridgeVersion = tasks.register<ComputeBridgeVersionTask>("computeBridgeVersion") {
  sourceDir = cppSrc
  dependencySources.from(tokenizerRustSources, layout.projectDirectory.file("src/main/java/NativeBridge.java"))
  cmakeListsFile = layout.projectDirectory.file("CMakeLists.txt")
  libtorchUrls = allLibtorchUrls
  outputFile = layout.buildDirectory.file("generated-resources/bridge-version.txt")
}

val nativeAbiIdentity = tasks.register("nativeAbiIdentity") {
  val header = layout.projectDirectory.file("src/main/cpp/training_loop.h")
  val java = layout.projectDirectory.file("src/main/java/NativeBridge.java")
  val target = layout.buildDirectory.file("generated-native-abi/pytorch-native-abi.properties")
  val torchVersion = libtorchVersion
  inputs.files(header, java)
  inputs.property("torchVersion", torchVersion)
  outputs.file(target)
  doLast {
    fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it) }
    val cAbi = sha256(header.asFile.readBytes())
    val jniAbi = sha256((cAbi + java.asFile.readText()).toByteArray(Charsets.UTF_8))
    target.get().asFile.apply {
      parentFile.mkdirs()
      writeText("abi=$jniAbi\ntorch=$torchVersion\n")
    }
  }
}

tasks.processResources { from(nativeAbiIdentity) }

val bridgeVersionElements: Configuration by configurations.creating {
  isCanBeConsumed = true
  isCanBeResolved = false
}

artifacts {
  add("bridgeVersionElements", layout.buildDirectory.file("generated-resources/bridge-version.txt")) {
    builtBy(computeBridgeVersion)
  }
}

// The published ifed-agent-abi version: what an agent advertises and a task pins. Distinct
// from the bridge hash above, which identifies the binary to download rather than the
// execution contract.
val agentAbiVersion = tasks.register("agentAbiVersion") {
  val source = rootProject.layout.projectDirectory
    .file("engine/pytorch/python/abi/agent/pyproject.toml")
  val target = layout.buildDirectory.file("generated-resources/agent-abi-version.txt")
  inputs.file(source)
  outputs.file(target)
  doLast {
    val version = PytorchDependencies.readProjectVersion(source.asFile)
    target.get().asFile.apply { parentFile.mkdirs() }.writeText(version)
  }
}

// The advertised ABI version is hand-written while the hash is derived, so nothing otherwise
// stops a bridge source change from shipping under an unchanged ABI id. The lock ties them.
val bridgeAbiLockFile = layout.projectDirectory.file("bridge-abi.lock").asFile
val agentAbiPyprojectFile = rootProject.layout.projectDirectory
  .file("engine/pytorch/python/abi/agent/pyproject.toml").asFile
val bridgeHashFile = layout.buildDirectory.file("generated-resources/bridge-version.txt")

val checkBridgeAbiLock = tasks.register("checkBridgeAbiLock") {
  dependsOn(computeBridgeVersion)
  val lockFile = bridgeAbiLockFile
  val pyproject = agentAbiPyprojectFile
  val hashFile = bridgeHashFile
  inputs.file(hashFile)
  inputs.file(lockFile)
  inputs.file(pyproject)
  doLast {
    val hash = hashFile.get().asFile.readText().trim()
    val version = PytorchDependencies.readProjectVersion(pyproject)
    val locked = lockFile.takeIf { it.exists() }?.readLines()
      ?.firstOrNull { it.isNotBlank() && !it.startsWith("#") }
      ?.trim()?.split(Regex("\\s+"))?.takeIf { it.size == 2 }
      ?: throw GradleException("$lockFile is missing or malformed")
    if (locked[0] == version && locked[1] == hash) return@doLast
    val why = if (locked[1] != hash && locked[0] == version) {
      "the bridge sources changed (hash $hash, locked ${locked[1]}) but ifed-agent-abi is still $version"
    } else {
      "the lock records ${locked[0]}/${locked[1]}, the tree has $version/$hash"
    }
    throw GradleException(
      "bridge ABI lock is stale: $why.\n" +
        "Agents advertise the ifed-agent-abi version, so a changed bridge under an unchanged " +
        "version cannot be detected at run time. Bump `version` in " +
        "engine/pytorch/python/abi/agent/pyproject.toml when the bridge sources change, then run:\n" +
        "  ./gradlew :engine:pytorch:agent:updateBridgeAbiLock"
    )
  }
}

tasks.register("updateBridgeAbiLock") {
  dependsOn(computeBridgeVersion)
  val lockFile = bridgeAbiLockFile
  val pyproject = agentAbiPyprojectFile
  val hashFile = bridgeHashFile
  doLast {
    val hash = hashFile.get().asFile.readText().trim()
    val version = PytorchDependencies.readProjectVersion(pyproject)
    BridgeAbiLock.update(lockFile, version, hash)
    logger.lifecycle("bridge-abi.lock updated: $version $hash")
  }
}

val agentAbiVersionElements: Configuration by configurations.creating {
  isCanBeConsumed = true
  isCanBeResolved = false
}

artifacts {
  add("agentAbiVersionElements", layout.buildDirectory.file("generated-resources/agent-abi-version.txt")) {
    builtBy(agentAbiVersion, checkBridgeAbiLock)
  }
}

// Native libs ship via System.load() from pytorch.agent.bridge.path (not classpath);
// @loader_path / $ORIGIN resolves co-located libtorch deps.

val nativeLibDir = nativeOutDir.get().asFile
val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
val tierNeedsNative = extra["ifedTierNeedsNative"] as Boolean
val testJniBoundary = if (cmakeBuild != null) {
  val cmakeDir = layout.buildDirectory.dir("cmake-build").get().asFile
  val buildJniBoundaryTest = tasks.register<Exec>("buildJniBoundaryTest") {
    dependsOn(cmakeBuild)
    commandLine("cmake", "--build", cmakeDir.absolutePath, "--target", "jni_boundary_test", "--config", "Release")
  }
  tasks.register<Exec>("testJniBoundary") {
    dependsOn(buildJniBoundaryTest)
    commandLine(cmakeDir.resolve("tests/jni_boundary_test").absolutePath)
  }
} else null
tasks.test {
  if (tierNeedsNative && copyLibtorchDeps != null) dependsOn(copyLibtorchDeps)
  if (tierNeedsNative && testJniBoundary != null) dependsOn(testJniBoundary)
  if (tierNeedsVenv) dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  maxHeapSize = "4g"
  jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED", "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED", "--add-opens", "java.base/java.nio=ALL-UNNAMED",
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED", "--add-opens", "java.base/java.util=ALL-UNNAMED")
  jvmArgs("-Dpytorch.agent.bridge.path=${nativeLibDir.absolutePath}")
  systemProperty("pytorch.test.venv", rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath)
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  api(project(":engine:api:agent"))
  implementation(project(":common:std"))
  implementation(project(":engine:pytorch:common"))
  implementation(project(":dataset:api"))
  implementation(project(":dataset:common"))

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(project(":common:safetensors"))
  testImplementation(project(":dataset:chronicleQueue"))
}
