plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginNoArg)
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
}

noArg {
  annotation("org.jetbrains.ifed.common.std.NoArg")
}
