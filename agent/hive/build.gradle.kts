plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

dependencies {
  api(project(":agent:core"))
  implementation(project(":agent:factory"))
  implementation(project(":engine:factory:sandbox:agent"))
  implementation(project(":common:server"))
  implementation(project(":common:telemetry"))
  implementation(project(":common:std"))
  implementation(project(":common:safetensors"))
  implementation(project(":assigner:client"))
  implementation(project(":dataset:common"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":artifactStorage:factory"))
  implementation(platform(libs.gcloudBom))
  implementation(libs.gcloudStorage)
  implementation(libs.bundles.jackson)
  implementation(libs.jacksonYaml)
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  // oshi lands here and nowhere else: it binds JNA, which only one classloader in a process can link.
  implementation(libs.oshi)
  implementation(libs.bundles.logging)
  implementation(libs.parquetAvro)
  implementation(libs.hadoopCommon) {
    exclude(group = "org.apache.curator")
    exclude(group = "org.apache.zookeeper")
    exclude(group = "org.apache.kerby")
    exclude(group = "org.eclipse.jetty")
    exclude(group = "com.sun.jersey")
    exclude(group = "javax.servlet")
  }
  implementation(libs.hadoopMapreduce) {
    exclude(group = "org.apache.curator")
    exclude(group = "org.apache.zookeeper")
    exclude(group = "org.apache.kerby")
    exclude(group = "org.eclipse.jetty")
    exclude(group = "com.sun.jersey")
    exclude(group = "javax.servlet")
  }

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(kotlin("test"))
  testRuntimeOnly(libs.junitPlatformLauncher)
}

tasks.withType<Test> {
  jvmArgs(
    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "--add-opens", "java.base/java.nio=ALL-UNNAMED",
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens", "java.base/java.util=ALL-UNNAMED"
  )
}

val main = "org.jetbrains.ifed.agent.hive.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  isZip64 = true
  duplicatesStrategy = DuplicatesStrategy.INCLUDE
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
