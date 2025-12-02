plugins {
  `kotlin-dsl`
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  implementation(libs.kotlinGradlePlugin)
  implementation("org.jetbrains.kotlin:kotlin-noarg:2.2.20")
}
