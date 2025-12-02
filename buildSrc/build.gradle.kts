plugins {
  `kotlin-dsl`
}

kotlin {
  jvmToolchain(providers.gradleProperty("jvmVersion").get().toInt())
}

dependencies {
  implementation(libs.kotlinGradlePlugin)
  implementation("org.jetbrains.kotlin:kotlin-noarg:2.2.20")
}
