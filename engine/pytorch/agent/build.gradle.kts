import org.gradle.internal.os.OperatingSystem
import java.security.MessageDigest

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val cppSrc = layout.projectDirectory.dir("src/main/cpp")
val nativeOutDir = layout.buildDirectory.dir("native-libs")
val libtorchDir = layout.buildDirectory.dir("libtorch")

val os: OperatingSystem = OperatingSystem.current()
val arch: String = System.getProperty("os.arch")

// Pre-built libtorch is glibc-only; Linux aarch64 has no official CPU build.
// LIBTORCH_VARIANT: "cpu" (default) or "cuda" (CUDA 12.4, Linux x86_64 only).
val libtorchVariant: String = (findProperty("libtorchVariant") as? String)
  ?: System.getenv("LIBTORCH_VARIANT")
  ?: "cpu"

val libtorchVersion = "2.11.0"
val libtorchUrlMacAarch64 = "https://download.pytorch.org/libtorch/cpu/libtorch-macos-arm64-$libtorchVersion.zip"
val libtorchUrlLinuxX86Cpu = "https://download.pytorch.org/libtorch/cpu/libtorch-shared-with-deps-$libtorchVersion%2Bcpu.zip"
val libtorchUrlLinuxX86Cuda = "https://download.pytorch.org/libtorch/cu124/libtorch-shared-with-deps-$libtorchVersion%2Bcu124.zip"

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
    if (markerFile.exists()) return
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
    markerFile.writeText("ok")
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
    srcDir.listFiles()
      ?.filter { it.name.matches(libPattern) && !skip.containsMatchIn(it.name) }
      ?.forEach { src ->
        val dest = File(outDir, src.name)
        src.copyTo(dest, overwrite = true)
        if (isMac) {
          execOps.exec {
            commandLine("install_name_tool", "-add_rpath", "@loader_path", dest.absolutePath)
            isIgnoreExitValue = true
          }
          // libtorch 2.11.0+ hardcodes PyTorch's build path for libomp.
          execOps.exec {
            commandLine(
              "install_name_tool", "-change",
              "/opt/llvm-openmp/lib/libomp.dylib", "@loader_path/libomp.dylib",
              dest.absolutePath,
            )
            isIgnoreExitValue = true
          }
          // macOS rejects unsigned/invalid-signed dylibs.
          execOps.exec {
            commandLine("codesign", "--force", "--sign", "-", dest.absolutePath)
          }
        }
      }
  }
}

val downloadLibtorch = if (libtorchUrl != null) {
  tasks.register<DownloadLibtorchTask>("downloadLibtorch") {
    url = libtorchUrl
    outputDir = libtorchDir
  }
} else null

val cmakeBuild = if (downloadLibtorch != null) {
  tasks.register<CmakeBuildTask>("cmakeBuild") {
    dependsOn(downloadLibtorch)
    sourceDir = cppSrc
    cmakeListsDir = layout.projectDirectory.asFile.absolutePath
    prefixPath = File(libtorchDir.get().asFile, "libtorch").absolutePath
    cmakeBuildPath = layout.buildDirectory.dir("cmake-build").get().asFile.absolutePath
    outputDir = nativeOutDir
  }
} else null

val copyLibtorchDeps = if (cmakeBuild != null) {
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

// Hash inputs: every C++ source file (sorted by relative path), CMakeLists.txt,
// the full set of libtorch download URLs (sorted). 8-char hex prefix of SHA-256.
abstract class ComputeBridgeVersionTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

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
    digest.update(cmakeListsFile.get().asFile.readBytes())
    libtorchUrls.get().sorted().forEach { digest.update(it.toByteArray()) }
    val full = digest.digest().joinToString("") { b -> "%02x".format(b) }
    val hash = full.substring(0, 8)
    val out = outputFile.get().asFile
    out.parentFile.mkdirs()
    out.writeText(hash)
  }
}

// The torch.classes.ifed.* registry parsed from torch_library.cpp, each op carrying its SIGNATURE from the
// class headers, emitted as `{structural, assembly}` parts to MERGE into agent-pytorch's surface (add=additive,
// remove/signature-change=breaking; libtorch=patch). The C++ *impl* is not hashed here — agent-pytorch's own
// `impl` facet already hashes all of src/main (incl. cpp), so a pure-impl C++ edit lands there as a patch.
abstract class BridgeSurfaceTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:Input
  abstract val libtorchVersion: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun emit() {
    val dir = sourceDir.get().asFile
    val torchLib = sanitize(File(dir, "torch_library.cpp").readText())
    val headers = dir.listFiles { f -> f.extension == "h" }?.sortedBy { it.name }
      ?.joinToString("\n") { sanitize(it.readText()) } ?: ""
    outputFile.get().asFile.writeText(
      buildsrc.SurfaceProbe.partsJson(parse(torchLib, headers), mapOf("libtorch" to libtorchVersion.get()))
    )
  }

  private fun braceBody(s: String, startAfter: Int): String {  // balanced {...} from the first brace at/after startAfter
    val open = s.indexOf('{', startAfter); if (open < 0) return ""
    var depth = 0
    for (i in open until s.length) when (s[i]) {
      '{' -> depth++
      '}' -> if (--depth == 0) return s.substring(open + 1, i)
    }
    return ""
  }

  // Signature of a registered method = its declaration in the owning class's header (return + params + const),
  // whitespace-normalized. Not found (e.g. a shared base method) -> fall back to the bare name.
  private fun declText(headers: String, cppClass: String, method: String): String {
    // match the DEFINITION (…{), not a forward declaration (…;), so braceBody grabs the right class body.
    val cm = Regex("\\b(class|struct)\\s+${Regex.escape(cppClass)}\\b[^;{]*\\{").find(headers) ?: return method
    val body = braceBody(headers, cm.range.first)
    // Registered ops are public: keep only public sections (a `class` defaults private, a `struct` public),
    // so a private same-named helper can't be matched and the access label never pollutes the signature.
    val pub = StringBuilder(); var isPublic = cm.groupValues[1] == "struct"; var last = 0
    Regex("\\b(public|private|protected)\\s*:").findAll(body).forEach { m ->
      if (isPublic) pub.append(body, last, m.range.first)
      isPublic = m.groupValues[1] == "public"; last = m.range.last + 1
    }
    if (isPublic) pub.append(body, last, body.length)
    val pb = pub.toString()
    val mi = Regex("\\b${Regex.escape(method)}\\s*\\(").find(pb)?.range?.first ?: return method
    val start = maxOf(pb.lastIndexOf(';', mi), pb.lastIndexOf('{', mi), pb.lastIndexOf('}', mi)) + 1
    // end after the param-list's matching ')' — so a brace-initializer default (= {}) isn't mistaken for the body.
    val open = pb.indexOf('(', mi); var d = 0; var close = pb.length
    for (i in (if (open < 0) mi else open) until pb.length) { when (pb[i]) { '(' -> d++; ')' -> d-- }; if (d == 0 && i >= open) { close = i; break } }
    val semi = pb.indexOf(';', close); val brace = pb.indexOf('{', close)
    val end = when { semi < 0 -> if (brace < 0) pb.length else brace; brace < 0 -> semi; else -> minOf(semi, brace) }
    return pb.substring(start, minOf(end, pb.length)).replace(Regex("\\s+"), " ").trim()
  }

  private fun parse(src: String, headers: String): Map<String, Map<String, String>> {
    // shared column ops are lambda-defined (`c.def("tensor", [](…){ return s->value(); })`) -> map the
    // registered name to the CRTP-base method it calls, so its SIGNATURE can be resolved from the base header.
    fun template(name: String): Map<String, String> {
      val idx = Regex("void\\s+$name\\s*\\(").find(src)?.range?.first ?: return emptyMap()
      return Regex("c\\.def\\(\"([^\"]+)\",[^{]*\\{[^}]*?s->(\\w+)\\s*\\(").findAll(braceBody(src, idx))
        .associate { it.groupValues[1] to it.groupValues[2] }
    }
    val singular = template("def_singular_common")
    val plural = template("def_plural_common")
    val libIdx = Regex("TORCH_LIBRARY\\(ifed,\\s*m\\)\\s*\\{").find(src)?.range?.first
    val body = if (libIdx != null) braceBody(src, libIdx) else ""
    // depth-aware split on top-level ';' — def_pickle lambdas carry inner ';' and braces (sanitize()
    // already neutralized any bracket/';' inside a literal, so this counts real structure only)
    val stmts = mutableListOf<String>(); val sb = StringBuilder(); var depth = 0
    for (ch in body) when (ch) {
      '(', '[', '{' -> { depth++; sb.append(ch) }
      ')', ']', '}' -> { depth--; sb.append(ch) }
      ';' -> if (depth == 0) { stmts.add(sb.toString()); sb.setLength(0) } else sb.append(ch)
      else -> sb.append(ch)
    }
    if (sb.isNotBlank()) stmts.add(sb.toString())  // flush a trailing statement with no final ';'
    val varToName = mutableMapOf<String, String>()   // `auto x = m.class_<Cpp>("Name")` binds x -> Name
    val varToCpp = mutableMapOf<String, String>()    // and x -> Cpp (C++ type, for header lookup)
    val classMethods = linkedMapOf<String, MutableMap<String, String>>()  // registeredName -> (method -> signature)
    fun cppOf(stmt: String) = Regex("m\\.class_<([\\w:]+)>").find(stmt)?.groupValues?.get(1)?.substringAfterLast(':')
    fun collect(name: String, cpp: String, stmt: String) {  // explicit `.def("reg", &Cpp::method)` with real signatures
      val methods = classMethods.getOrPut(name) { sortedMapOf() }
      Regex("\\.def(?:_static)?\\(\"([^\"]+)\",\\s*&[\\w:]*::(\\w+)").findAll(stmt).forEach {
        methods[it.groupValues[1]] = declText(headers, cpp, it.groupValues[2])
      }
      val initAt = stmt.indexOf("torch::init<")
      if (initAt >= 0) {  // balance <> so a nested-template ctor arg (init<intrusive_ptr<Foo>>) isn't truncated
        val lt = stmt.indexOf('<', initAt); var d = 0; var gt = lt
        for (i in lt until stmt.length) { when (stmt[i]) { '<' -> d++; '>' -> d-- }; if (d == 0) { gt = i; break } }
        methods["__init__"] = "init<${stmt.substring(lt + 1, gt).replace(Regex("\\s+"), "")}>"
      }
      if ("def_pickle" in stmt) methods["__pickle__"] = "pickle"
    }
    for (stmt in stmts) {
      val reg = Regex("m\\.class_<[\\w:]+>\\(\"(\\w+)\"\\)").find(stmt)
      if (reg != null) {
        val name = reg.groupValues[1]; val cpp = cppOf(stmt) ?: name
        classMethods.getOrPut(name) { sortedMapOf() }
        collect(name, cpp, stmt)
        Regex("auto\\s+(\\w+)\\s*=\\s*m\\.class_<").find(stmt)?.let { varToName[it.groupValues[1]] = name; varToCpp[it.groupValues[1]] = cpp }
        continue
      }
      val common = Regex("def_(singular|plural)_common\\((\\w+)\\)").find(stmt)
      if (common != null) {
        val name = varToName[common.groupValues[2]] ?: continue
        val base = if (common.groupValues[1] == "singular") "SingularColumnBase" else "PluralColumnBase"
        val methods = classMethods.getOrPut(name) { sortedMapOf() }  // signature resolved from the CRTP base header
        (if (common.groupValues[1] == "singular") singular else plural).forEach { (reg, called) -> methods.putIfAbsent(reg, declText(headers, base, called)) }
        continue
      }
      val trimmed = stmt.trimStart()  // `float_col.def(...).def(...)` chain on a bound var
      for ((v, name) in varToName)
        if (Regex("^${Regex.escape(v)}\\b").containsMatchIn(trimmed) && (".def" in stmt || "torch::init" in stmt))
          collect(name, varToCpp[v] ?: name, stmt)
    }
    return classMethods.mapKeys { "torch.classes.ifed.${it.key}" }
  }

  // Strip C++ comments and neutralize structural chars ( (){}[];/ ) that appear INSIDE string/char
  // literals, so the brace/';' depth-counting and the '//' strip can't be corrupted by literal content.
  // Word chars inside literals are preserved so the `.def("name")` method-name regex still matches.
  private fun sanitize(raw: String): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
      val c = raw[i]
      when {
        c == '/' && i + 1 < raw.length && raw[i + 1] == '/' -> while (i < raw.length && raw[i] != '\n') i++
        c == '/' && i + 1 < raw.length && raw[i + 1] == '*' -> {
          i += 2; while (i + 1 < raw.length && !(raw[i] == '*' && raw[i + 1] == '/')) i++; i += 2
        }
        c == '"' || c == '\'' -> {
          out.append(c); i++
          while (i < raw.length && raw[i] != c) {
            if (raw[i] == '\\') { out.append("  "); i += 2 }  // drop escaped char (never a method-name char)
            else { out.append(if (raw[i] in "(){}[];/") ' ' else raw[i]); i++ }
          }
          if (i < raw.length) { out.append(c); i++ }
        }
        else -> { out.append(c); i++ }
      }
    }
    return out.toString()
  }
}

// Auto-generated bridge-version.txt — emitted to <build>/generated-resources/
// and consumed via the bridgeVersionElements configuration. Fast (just hashes
// C++ source); deploy.sh invokes this to derive the deployment version.
val computeBridgeVersion = tasks.register<ComputeBridgeVersionTask>("computeBridgeVersion") {
  sourceDir = cppSrc
  cmakeListsFile = layout.projectDirectory.file("CMakeLists.txt")
  libtorchUrls = allLibtorchUrls
  outputFile = layout.buildDirectory.file("generated-resources/bridge-version.txt")
}

val bridgeVersionElements: Configuration by configurations.creating {
  isCanBeConsumed = true
  isCanBeResolved = false
}

artifacts {
  add("bridgeVersionElements", layout.buildDirectory.file("generated-resources/bridge-version.txt")) {
    builtBy(computeBridgeVersion)
  }
}

// Native libs ship via System.load() from pytorch.agent.bridge.path (not classpath);
// @loader_path / $ORIGIN resolves co-located libtorch deps.

val nativeLibDir = nativeOutDir.get().asFile
val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
val tierNeedsNative = extra["ifedTierNeedsNative"] as Boolean
tasks.test {
  if (tierNeedsNative && copyLibtorchDeps != null) dependsOn(copyLibtorchDeps)
  if (tierNeedsVenv) dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  maxHeapSize = "4g"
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
}

// The native op/class contract (signatures) parsed from the C++ — merged into agent-pytorch's OWN surface
// as a structural facet (agent-pytorch is the jni; the bridge isn't a separate versioned component).
val libtorchVer = libtorchVersion  // capture before the task property of the same name shadows it
val bridgeParts = tasks.register<BridgeSurfaceTask>("bridgeParts") {
  group = "versioning"
  description = "Parse torch.classes.ifed.* (with signatures) from torch_library.cpp into parts merged into agent-pytorch's surface."
  sourceDir = cppSrc
  libtorchVersion = libtorchVer
  outputFile = layout.buildDirectory.file("bridge-parts.json")
  outputs.upToDateWhen { false }  // a probe must always reflect current state
}

// agent-server-pytorch WIRE CONTRACT surface for `./version` (referenced from versions/registry.json). Three fixed
// facets: op registry (torch.classes.ifed.* from bridgeParts — add=minor, remove/sig=major), the state-envelope
// format (IFED magic+version from safetensors.cpp — change=breaking), and the FederateConfigJson schema (Jackson-
// tolerant, so an impl-hash => patch). The safetensors state payload itself is per-plan/opaque, not in the contract.
val wireSurface by tasks.registering {
  group = "versioning"
  description = "Write the agent-server-pytorch wire contract surface to build/wire-surface.json for ./version."
  dependsOn(bridgeParts)
  // Capture concrete File/Provider locals at config time (no script-object refs in doLast — config-cache safe).
  val bridgeOut = bridgeParts.flatMap { it.outputFile }
  val safetensorsFile = cppSrc.file("safetensors.cpp").asFile
  val configFile = rootProject.file("engine/pytorch/common/src/main/kotlin/FederateConfigJson.kt")
  val outFile = layout.buildDirectory.file("wire-surface.json")
  outputs.file(outFile)
  outputs.upToDateWhen { false }
  doLast {
    @Suppress("UNCHECKED_CAST")
    val bp = groovy.json.JsonSlurper().parse(bridgeOut.get().asFile) as Map<String, Any?>
    val surface = linkedMapOf<String, Any>()
    (bp["structural"] as? Map<String, Map<String, String>>)?.forEach { (cls, methods) ->  // op:* execution surface
      surface["op:$cls"] = mapOf("kind" to "structural",
        "members" to methods.entries.associate { it.key to mapOf("type" to it.value, "required" to false) }.toSortedMap())
    }
    val cpp = safetensorsFile.readText()  // envelope: IFED magic + version
    val magic = Regex("""TORCH_ARCHIVE_MAGIC\s*=\s*\{([^}]*)\}""").find(cpp)?.groupValues?.get(1)?.replace(Regex("[^A-Za-z0-9]"), "") ?: "?"
    val version = Regex("""TORCH_ARCHIVE_VERSION\s*=\s*(\d+)""").find(cpp)?.groupValues?.get(1) ?: "?"
    surface["envelope"] = mapOf("kind" to "structural", "members" to mapOf(
      "magic" to mapOf("type" to magic, "required" to false),
      "version" to mapOf("type" to version, "required" to false)))
    val md = MessageDigest.getInstance("SHA-256").apply { update(configFile.readBytes()) }  // config schema -> patch
    surface["config"] = mapOf("kind" to "impl", "hash" to md.digest().joinToString("") { "%02x".format(it) }.take(12))
    surface["assembly"] = mapOf("kind" to "assembly", "deps" to (bp["assembly"] ?: emptyMap<String, String>()))
    outFile.get().asFile.writeText(groovy.json.JsonOutput.toJson(surface))
  }
}
