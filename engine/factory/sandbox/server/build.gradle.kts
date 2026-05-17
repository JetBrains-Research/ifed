plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val workerJar by configurations.creating {
  isCanBeResolved = true
  isCanBeConsumed = false
}

dependencies {
  workerJar(project(path = ":engine:sandbox:server:service", configuration = "shadow"))
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))
  implementation(project(":engine:pytorch:common"))
  implementation(project(":engine:pytorch:server"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  api(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:sandbox:isolation:linux"))
  api(project(":engine:sandbox:pool"))
  implementation(project(":engine:sandbox:server:proxy"))

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":tool"))
  testImplementation(project(":engine:kotlin:common"))
}

tasks.processResources {
  from(workerJar) {
    into("embedded")
    rename { "server-worker.jar" }
  }
}
