plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
  implementation(project(":engine:api"))
  implementation(project(":engine:server:api"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":common:serialize"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.kotlinxIoCore)
  implementation(libs.kotlinxCoroutines)
  implementation(platform(libs.grpcBom))
  implementation("io.grpc:grpc-netty")
  // Native transports for Unix domain sockets (KQueue for macOS, Epoll for Linux)
  implementation(variantOf(libs.nettyKqueueOsxX86) { classifier("osx-x86_64") })
  implementation(variantOf(libs.nettyKqueueOsxAarch64) { classifier("osx-aarch_64") })
  implementation(variantOf(libs.nettyEpollLinuxX86) { classifier("linux-x86_64") })
  implementation(variantOf(libs.nettyEpollLinuxAarch64) { classifier("linux-aarch_64") })
}
