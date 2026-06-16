import buildsrc.convention.SetupPytorchVenv

// Shared PyTorch test venv setup task. Registered once at the root project so its
// output directory has a single producer; modules with pytorch tests opt in via:
//   tasks.test { dependsOn(rootProject.tasks.named("setupPytorchVenv")) }
tasks.register<SetupPytorchVenv>("setupPytorchVenv") {
  venvDir = layout.buildDirectory.dir("pytorch-test-venv")
  workspaceDir = layout.projectDirectory.dir("engine/pytorch/python")
  lockFile = layout.projectDirectory.file("engine/pytorch/python/uv.lock")
  bridgeLibsDir = project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs")
  dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
}
