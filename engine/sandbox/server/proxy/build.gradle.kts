plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":common:std"))
  implementation(project(":engine:api:common"))
  implementation(project(":engine:api:server"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:pool"))
  implementation(project(":common:serialize"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxIoCore)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)
  implementation(platform(libs.grpcBom))
  implementation(libs.grpcNetty)
  implementation(variantOf(libs.nettyKqueueOsxX86) { classifier("osx-x86_64") })
  implementation(variantOf(libs.nettyKqueueOsxAarch64) { classifier("osx-aarch_64") })
  implementation(variantOf(libs.nettyEpollLinuxX86) { classifier("linux-x86_64") })
  implementation(variantOf(libs.nettyEpollLinuxAarch64) { classifier("linux-aarch_64") })
}
