import buildsrc.convention.SetupPytorchVenv

// Shared PyTorch test venv setup task. Registered once at the root project so its
// output directory has a single producer; modules with pytorch tests opt in via:
//   tasks.test { dependsOn(rootProject.tasks.named("setupPytorchVenv")) }
tasks.register<SetupPytorchVenv>("setupPytorchVenv") {
  venvDir = layout.buildDirectory.dir("pytorch-test-venv")
  pythonPackageRoot = layout.projectDirectory.dir("engine/pytorch/python")
  // Re-run (and refresh the venv) whenever the pure-Python IFED sources change.
  ifedSources.from(
    listOf("sdk", "compiler", "server").map {
      layout.projectDirectory.dir("engine/pytorch/python/$it/src")
    }
  )
}
