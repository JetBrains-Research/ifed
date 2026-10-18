import buildsrc.convention.SetupUvVenv

val pytorchNativeLibs = project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs")

// Service images build with the base image's `gradle`, not the wrapper, so the versions must match.
val wrapperGradleVersion =
  Regex("""gradle-([\d.]+)-bin\.zip""")
    .find(file("gradle/wrapper/gradle-wrapper.properties").readText())
    ?.groupValues?.get(1)
require(gradle.gradleVersion == wrapperGradleVersion) {
  "Gradle ${gradle.gradleVersion} is running a build pinned to $wrapperGradleVersion " +
    "(gradle/wrapper/gradle-wrapper.properties); the `FROM gradle:` tags must match it too"
}

// Shared PyTorch test venv setup task. Registered once at the root project so its
// output directory has a single producer; modules with pytorch tests opt in via:
//   tasks.test { dependsOn(rootProject.tasks.named("setupPytorchVenv")) }
tasks.register<SetupUvVenv>("setupPytorchVenv") {
  venvDir = layout.buildDirectory.dir("pytorch-test-venv")
  workspaceDir = layout.projectDirectory.dir("engine/pytorch/python")
  lockFile = layout.projectDirectory.file("engine/pytorch/python/uv.lock")
  allPackages.set(true)
  localPackages.set(listOf("sdk", "abi/server", "abi/agent"))
  extraEnv.put("IFED_BRIDGE_PATH", pytorchNativeLibs.map { it.asFile.absolutePath })
  // Match the executor project's Python minor.
  extraEnv.put("UV_PYTHON", "3.13")
  // extraEnv tracks the path string, not the payload behind it.
  inputs.files(pytorchNativeLibs.map { it.asFileTree.matching { include("libpytorch_agent_bridge*") } })
  dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
}

// The host `ifed-agent-abi` wheel. Calls the wheel-only target, not `wheel-native-host`, whose
// build-native prerequisite shells back into gradle and would deadlock on this build's lock.
val buildPytorchAgentAbiWheel = tasks.register<Exec>("buildPytorchAgentAbiWheel") {
  dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
  inputs.files(
    fileTree("engine/pytorch/python/abi/agent") {
      exclude("**/.venv/**", "**/build/**", "**/dist/**", "**/__pycache__/**", "**/*.egg-info/**")
    },
  )
  // A file tree, not inputs.dir: the dir is absent where copyLibtorchDeps is the no-op stub.
  inputs.files(pytorchNativeLibs.map { it.asFileTree.matching { include("libpytorch_agent_bridge*") } })
  // The wheel itself, so removing it from a shared dist/ re-runs the build.
  outputs.files(
    fileTree("engine/pytorch/python/dist") { include("ifed_agent_abi-*") },
  )
  workingDir = layout.projectDirectory.dir("engine/pytorch/python").asFile
  commandLine("make", "wheel-agent-abi")
}

// Wheels into engine/pytorch/python/dist, for tests whose tasks resolve the ifed packages from
// their own venv: the working tree's versions are normally ahead of the published index.
tasks.register<Exec>("buildPytorchWheels") {
  workingDir = layout.projectDirectory.dir("engine/pytorch/python").asFile
  commandLine("make", "wheels-pure")
}

// Shared meter test venv (trackio client). Opt in via the `meter.test.venv` property.
tasks.register<SetupUvVenv>("setupMeterVenv") {
  venvDir = layout.buildDirectory.dir("meter-test-venv")
  workspaceDir = layout.projectDirectory.dir("meter/python")
  lockFile = layout.projectDirectory.file("meter/python/uv.lock")
}

gradle.projectsEvaluated {
  val toolProject = project(":tool")
  val artifacts = toolProject.configurations.getByName("runtimeClasspath").incoming.artifactView {
      componentFilter { it is ModuleComponentIdentifier }
  }.artifacts
  toolProject.tasks.register("writeThirdPartyRuntimeInventory") {
    notCompatibleWithConfigurationCache("Reads resolved module metadata for release review")
    val outputFile = toolProject.layout.buildDirectory.file("reports/third-party-runtime.txt")
    outputs.file(outputFile)
    doLast {
      val coordinates = artifacts.artifacts.mapNotNull { artifact ->
        (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { "${it.group}:${it.module}:${it.version}" }
      }.distinct().sorted()
      outputFile.get().asFile.apply {
        parentFile.mkdirs()
        writeText(coordinates.joinToString("\n", postfix = "\n"))
      }
    }
  }
}

// CI deployable manifest — see docs/deploy/ci-cd.md and script/ci/affected.sh.
// extraPaths are repo-relative path PREFIXES the JVM dependency graph cannot see.
data class Deployable(
  val name: String,
  val kind: String,
  val entry: List<String> = emptyList(),
  val extraPaths: List<String> = emptyList(),
  val stgn: String? = null,
  val prod: String? = null,
  val versionFile: String? = null,
  val versionFormat: String? = null,
  val artifactUrl: String? = null,
  // False keeps a change that marks only this deployable off the test tiers.
  val tested: Boolean = true,
) : java.io.Serializable {
  companion object {
    // Consumed by affected.sh; an unknown value would drop the deployable from every output.
    val KINDS = setOf("service", "cli", "maven-lib", "py-lib", "native-dep")
    val FORMATS = setOf("plain", "pyproject")
  }

  init {
    require(kind in KINDS) { "$name: unknown kind '$kind', expected one of $KINDS" }
    require((versionFile == null) == (versionFormat == null)) {
      "$name: versionFile and versionFormat must be set together"
    }
    require(versionFormat == null || versionFormat in FORMATS) {
      "$name: unknown versionFormat '$versionFormat', expected one of $FORMATS"
    }
    require(kind != "maven-lib" || artifactUrl?.contains("{version}") == true) {
      "$name: Maven libraries require an artifactUrl with a {version} placeholder"
    }
    // cd.yaml deploys one matrix entry per deployable that declares the pair.
    require((stgn == null) == (prod == null)) {
      "$name: stgn and prod upgrade scripts must be declared together"
    }
    require(kind != "service" || stgn != null) {
      "$name: a service needs both stgn and prod upgrade scripts"
    }
  }
}

val deployables = listOf(
  Deployable(
    name = "driver",
    kind = "service",
    entry = listOf(":driver:server"),
    extraPaths = listOf("driver/server/Dockerfile", "driver/helm", "driver/stgn", "driver/prod"),
    stgn = "driver/stgn/upgrade.sh",
    prod = "driver/prod/upgrade.sh",
  ),
  Deployable(
    name = "assigner",
    kind = "service",
    entry = listOf(":assigner:server"),
    extraPaths = listOf("assigner/server/Dockerfile", "assigner/helm", "assigner/stgn", "assigner/prod"),
    stgn = "assigner/stgn/upgrade.sh",
    prod = "assigner/prod/upgrade.sh",
  ),
  Deployable(
    name = "executor",
    kind = "service",
    entry = listOf(":executor:server"),
    extraPaths = listOf(
      "executor/server/Dockerfile",
      "script/native/compile-python-bridge.sh",
      "script/native/build-python-bridge-linux.sh",
      "executor/server/entrypoint.sh",
      "executor/helm",
      "executor/stgn",
      "executor/prod",
    ),
    stgn = "executor/stgn/upgrade.sh",
    prod = "executor/prod/upgrade.sh",
  ),
  Deployable(
    name = "meter",
    kind = "service",
    entry = listOf(":meter:server"),
    extraPaths = listOf("meter/server/Dockerfile", "meter/helm", "meter/stgn", "meter/prod", "meter/python",
      "script/native/compile-python-bridge.sh", "script/native/build-python-bridge-linux.sh"),
    stgn = "meter/stgn/upgrade.sh",
    prod = "meter/prod/upgrade.sh",
  ),
  Deployable(
    name = "agent-hive",
    kind = "service",
    entry = listOf(":agent:hive"),
    extraPaths = listOf(
      "agent/hive/Dockerfile",
      "script/native/prepare-hive-bridge.sh",
      "script/native/hive-bridge.py",
      "agent/hive/helm",
      "agent/hive/stgn",
      "agent/hive/prod",
      "engine/pytorch/python/diag-task/plan.py",
    ),
    stgn = "agent/hive/stgn/upgrade.sh",
    prod = "agent/hive/prod/upgrade.sh",
  ),
  Deployable(
    name = "oauth-apikey",
    kind = "service",
    entry = listOf(":auth:apikey"),
    extraPaths = listOf("auth/apikey/Dockerfile", "auth/apikey/helm", "auth/apikey/stgn", "auth/apikey/prod"),
    stgn = "auth/apikey/stgn/upgrade.sh",
    prod = "auth/apikey/prod/upgrade.sh",
  ),
  Deployable(
    name = "api-gate",
    kind = "service",
    extraPaths = listOf("api-gate"),
    stgn = "api-gate/stgn/upgrade.sh",
    prod = "api-gate/prod/upgrade.sh",
    tested = false,
  ),
  Deployable(
    name = "oauth-forward",
    kind = "service",
    extraPaths = listOf("auth/forward"),
    stgn = "auth/forward/stgn/upgrade.sh",
    prod = "auth/forward/prod/upgrade.sh",
    tested = false,
  ),
  Deployable(
    name = "oauth-bearer",
    kind = "service",
    extraPaths = listOf("auth/bearer"),
    stgn = "auth/bearer/stgn/upgrade.sh",
    prod = "auth/bearer/prod/upgrade.sh",
    tested = false,
  ),
  Deployable(
    name = "temporal",
    kind = "service",
    entry = listOf(":temporal:server", ":temporal:database"),
    extraPaths = listOf(
      "temporal/server/Dockerfile",
      "temporal/database/Dockerfile",
      "temporal/helm",
      "temporal/stgn",
      "temporal/prod",
      "temporal/client-cert.conf",
      "temporal/cluster-cert.conf",
    ),
    stgn = "temporal/stgn/upgrade.sh",
    prod = "temporal/prod/upgrade.sh",
  ),
  Deployable(
    name = "monitoring",
    kind = "service",
    extraPaths = listOf("monitoring", "grafana"),
    stgn = "monitoring/stgn/upgrade.sh",
    prod = "monitoring/prod/upgrade.sh",
    tested = false,
  ),
  // scaffold-task is synced into the CLI's resources by :tool:syncPytorchTemplates.
  Deployable(
    name = "tool",
    kind = "cli",
    entry = listOf(":tool"),
    extraPaths = listOf(
      "engine/pytorch/python/scaffold-task",
      "engine/pytorch/python/diag-task/plan.py",
      "engine/pytorch/python/abi/agent/pyproject.toml",
      "engine/pytorch/python/check_torch_versions.py",
    ),
    stgn = "tool/stgn/upgrade.sh",
    prod = "tool/prod/upgrade.sh",
  ),
  Deployable(
    name = "agent-sdk",
    kind = "maven-lib",
    entry = listOf(":agent:factory"),
    extraPaths = listOf("agent/deploy.sh", "engine/pytorch/python/diag-task/plan.py"),
    versionFile = "agent/VERSION",
    versionFormat = "plain",
    artifactUrl = "https://packages.jetbrains.team/maven/p/ij/intellij-dependencies/" +
      "org/jetbrains/ifed/agent/factory/agent-factory/{version}/agent-factory-{version}.jar",
  ),
  Deployable(
    name = "ifed",
    kind = "py-lib",
    extraPaths = listOf("engine/pytorch/python/sdk"),
    versionFile = "engine/pytorch/python/VERSION",
    versionFormat = "plain",
  ),
  Deployable(
    name = "ifed-server-abi",
    kind = "py-lib",
    extraPaths = listOf("engine/pytorch/python/abi/server"),
    versionFile = "engine/pytorch/python/abi/server/pyproject.toml",
    versionFormat = "pyproject",
  ),
  Deployable(
    name = "ifed-agent-abi",
    kind = "py-lib",
    extraPaths = listOf(
      "engine/pytorch/python/abi/agent",
      "engine/pytorch/python/Dockerfile.native-wheel",
      "engine/pytorch/python/check_torch_versions.py",
    ),
    versionFile = "engine/pytorch/python/abi/agent/pyproject.toml",
    versionFormat = "pyproject",
  ),
  Deployable(
    name = "pytorch-agent-bridge",
    kind = "native-dep",
    extraPaths = listOf(
      "engine/pytorch/agent/src/main/cpp",
      "engine/pytorch/agent/src/main/rust",
      "engine/pytorch/agent/CMakeLists.txt",
      "engine/pytorch/agent/build.gradle.kts",
      "engine/pytorch/python/abi/agent/pyproject.toml",
      "engine/pytorch/python/check_torch_versions.py",
      "engine/pytorch/agent/bridge-abi.lock",
      "engine/pytorch/agent/deploy.sh",
      "engine/pytorch/agent/seed-bridge.sh",
      "engine/pytorch/agent/Dockerfile.bridge",
      "engine/pytorch/agent/Dockerfile.linux-build",
      "engine/pytorch/agent/Dockerfile.linux-cuda-build",
    ),
  ),
)

abstract class DumpDeployablesTask : DefaultTask() {
  @get:Input
  abstract val manifest: ListProperty<Deployable>

  @get:Input
  abstract val projectDirs: MapProperty<String, String>

  @get:Input
  abstract val projectDeps: MapProperty<String, List<String>>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun dump() {
    val dirs = projectDirs.get()
    val deps = projectDeps.get()
    // The graph is wired only for an exact task name, so an abbreviated one must not write junk.
    require(dirs.isNotEmpty()) { "no project graph: invoke the task as dumpDeployables, in full" }

    val names = manifest.get().map { it.name }
    require(names.toSet().size == names.size) {
      "duplicate deployable names: " + names.groupBy { it }.filterValues { it.size > 1 }.keys
    }
    // A path Gradle does not know resolves to an empty module list, which deploys nothing.
    manifest.get().forEach { d ->
      d.entry.forEach { require(dirs.containsKey(it)) { "${d.name}: unknown project path $it" } }
    }

    fun modulesOf(entry: List<String>): List<String> {
      val seen = LinkedHashSet<String>()
      val queue = ArrayDeque(entry)
      while (queue.isNotEmpty()) {
        val path = queue.removeFirst()
        if (!seen.add(path)) continue
        deps[path]?.forEach { if (it !in seen) queue.addLast(it) }
      }
      return seen.mapNotNull { dirs[it] }.sorted()
    }

    val json = mapOf(
      "projects" to dirs.entries.sortedBy { it.value }.associate { it.value to it.key },
      "deployables" to manifest.get().associate { d ->
        d.name to mapOf(
          "kind" to d.kind,
          "modules" to modulesOf(d.entry),
          "extraPaths" to d.extraPaths,
          "stgn" to d.stgn,
          "prod" to d.prod,
          "versionFile" to d.versionFile,
          "versionFormat" to d.versionFormat,
          "artifactUrl" to d.artifactUrl,
          "tested" to d.tested,
        )
      },
    )

    val out = outputFile.get().asFile
    out.parentFile.mkdirs()
    out.writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(json)) + "\n")
    logger.lifecycle("Wrote $out")
  }
}

val dumpDeployables = tasks.register<DumpDeployablesTask>("dumpDeployables") {
  group = "ci"
  description = "Writes build/ci/deployables.json: the deployable manifest plus the resolved project graph."
  manifest = deployables
  outputFile = layout.buildDirectory.file("ci/deployables.json")
}

// Realizing every configuration of every subproject is too expensive to do for other builds.
if (gradle.startParameter.taskNames.any { it.substringAfterLast(":") == "dumpDeployables" }) {
  gradle.projectsEvaluated {
    val root = rootDir
    val projects = gradle.rootProject.subprojects
    dumpDeployables.configure {
      projectDirs.set(
        projects.associate { it.path to it.projectDir.relativeTo(root).invariantSeparatorsPath },
      )
      projectDeps.set(
        projects.associate { p ->
          // Every configuration a module declares, custom ones (workerJar, bridgeVersion) included.
          p.path to p.configurations
            .filterNot { it.name.contains("test", ignoreCase = true) }
            .flatMap { c -> c.dependencies.withType(ProjectDependency::class.java).map { it.path } }
            .distinct()
            .sorted()
        },
      )
    }
  }
}
