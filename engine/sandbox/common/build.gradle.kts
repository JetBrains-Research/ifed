plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":common:std"))
  implementation(platform(libs.grpcBom))
  implementation(variantOf(libs.nettyKqueueOsxX86) { classifier("osx-x86_64") })
  implementation(variantOf(libs.nettyKqueueOsxAarch64) { classifier("osx-aarch_64") })
  implementation(variantOf(libs.nettyEpollLinuxX86) { classifier("linux-x86_64") })
  implementation(variantOf(libs.nettyEpollLinuxAarch64) { classifier("linux-aarch_64") })
  implementation(libs.bundles.logging)

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}
