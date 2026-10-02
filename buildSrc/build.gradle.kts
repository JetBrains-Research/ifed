plugins {
  `kotlin-dsl`
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  implementation(libs.kotlinGradlePlugin)
  implementation(libs.kotlinNoArg)
  implementation(libs.tomlj)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.test { useJUnitPlatform() }
