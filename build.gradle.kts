import buildsrc.convention.SetupUvVenv

// Shared PyTorch test venv setup task. Registered once at the root project so its
// output directory has a single producer; modules with pytorch tests opt in via:
//   tasks.test { dependsOn(rootProject.tasks.named("setupPytorchVenv")) }
tasks.register<SetupUvVenv>("setupPytorchVenv") {
  venvDir = layout.buildDirectory.dir("pytorch-test-venv")
  workspaceDir = layout.projectDirectory.dir("engine/pytorch/python")
  lockFile = layout.projectDirectory.file("engine/pytorch/python/uv.lock")
  allPackages.set(true)
  // Native bridge libs the editable ifed-agent-abi build hook copies into its wheel.
  extraEnv.put(
    "IFED_BRIDGE_PATH",
    project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs").map { it.asFile.absolutePath },
  )
  dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
}

// Pure-python wheels into engine/pytorch/python/dist, for tests whose tasks resolve `ifed-sdk`
// from their own venv: the working tree's VERSION is normally ahead of the published index.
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
