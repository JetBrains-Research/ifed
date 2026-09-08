import buildsrc.convention.SetupUvVenv

val pytorchNativeLibs = project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs")

// Shared PyTorch test venv setup task. Registered once at the root project so its
// output directory has a single producer; modules with pytorch tests opt in via:
//   tasks.test { dependsOn(rootProject.tasks.named("setupPytorchVenv")) }
tasks.register<SetupUvVenv>("setupPytorchVenv") {
  venvDir = layout.buildDirectory.dir("pytorch-test-venv")
  workspaceDir = layout.projectDirectory.dir("engine/pytorch/python")
  lockFile = layout.projectDirectory.file("engine/pytorch/python/uv.lock")
  allPackages.set(true)
  // ifed-agent-abi syncs as an editable workspace member, which carries no payload and
  // resolves the bridge from this path at import time instead.
  extraEnv.put("IFED_BRIDGE_PATH", pytorchNativeLibs.map { it.asFile.absolutePath })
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
  dependsOn(buildPytorchAgentAbiWheel)
  workingDir = layout.projectDirectory.dir("engine/pytorch/python").asFile
  commandLine("make", "wheels-pure")
}

// Shared meter test venv (trackio client). Opt in via the `meter.test.venv` property.
tasks.register<SetupUvVenv>("setupMeterVenv") {
  venvDir = layout.buildDirectory.dir("meter-test-venv")
  workspaceDir = layout.projectDirectory.dir("meter/python")
  lockFile = layout.projectDirectory.file("meter/python/uv.lock")
}
