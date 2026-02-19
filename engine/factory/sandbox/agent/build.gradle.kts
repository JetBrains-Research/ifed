plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val workerJar by configurations.creating {
  isCanBeResolved = true
  isCanBeConsumed = false
}

dependencies {
  workerJar(project(path = ":engine:sandbox:agent:service", configuration = "shadow"))
  api(project(":engine:api:common"))
  api(project(":engine:api:agent"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  api(project(":engine:sandbox:isolation:factory"))
  api(project(":engine:sandbox:pool"))
  implementation(project(":engine:sandbox:agent:proxy"))
}

tasks.processResources {
  from(workerJar) {
    into("embedded")
    rename { "agent-worker.jar" }
  }
}
