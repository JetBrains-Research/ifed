import java.util.zip.ZipFile

plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.shadowJar)
  `maven-publish`
}

version = file("$projectDir/../VERSION").readText().trim()

val bridgeVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

tasks.processResources {
  from(bridgeVersion)
}

dependencies {
  implementation(project(":common:std"))
  api(project(":agent:api"))
  implementation(project(":agent:core"))
  api(project(":dataset:api"))
  implementation(project(":dataset:common"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":assigner:client"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":population"))
  implementation(libs.bundles.logging)
  implementation(libs.kotlinxCoroutines)
  bridgeVersion(project(path = ":engine:pytorch:agent", configuration = "bridgeVersionElements"))

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":assigner:api:http"))
}

tasks.test {
  // ChronicleQueue runs in-process here (AgentFactory opens the datastore).
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
}

// Dependencies provided by the IntelliJ platform — exclude from shadow jar to avoid classloader conflicts
val platformProvidedGroups = setOf(
  "org.jetbrains.kotlin",
  "org.jetbrains.kotlinx",
  "org.slf4j",
  "ch.qos.logback",
  // JNA must come from the host: its jnidispatch native can only be loaded by one classloader, and the IDE
  // loads it early from `jna.boot.library.path` with `jna.nosys`/`jna.noclasspath` set. A second copy in the
  // plugin classloader can then never link ("Unable to locate JNA native support library").
  "net.java.dev.jna",
  // oshi follows JNA for the same reason, one level up: a bundled oshi is what binds to the host's JNA, so
  // pinning it here means re-pinning every time the platform moves JNA. Taking oshi from the host makes that
  // pairing the host's problem — it ships and tests them together. Requires the plugin to keep declaring
  // `intellij.libraries.oshi.core`. The version in libs.versions.toml still governs hive and the CLI, where
  // Gradle resolves oshi and JNA as one consistent set.
  "com.github.oshi",
)

tasks.shadowJar {
  // shadowJar is only for publishing (Maven artifact for IntelliJ plugin).
  // Internal modules depend on the standard jar with transitive dependencies.
  archiveClassifier.set("all")
  mergeServiceFiles()
  dependencies {
    exclude { it.moduleGroup in platformProvidedGroups }
  }
  // The IDE and its plugins ship jackson too; a second copy in the plugin classloader breaks linkage.
  relocate("com.fasterxml.jackson", "org.jetbrains.ifed.shaded.com.fasterxml.jackson")
  // Shadow's mergeServiceFiles() misses grpc-core's PickFirstLoadBalancerProvider.
  // Create a resource that will be included in the jar with all required providers.
  from(project.provider {
    val tmpDir = temporaryDir.resolve("grpc-fix/META-INF/services")
    tmpDir.mkdirs()
    tmpDir.resolve("io.grpc.LoadBalancerProvider").writeText(
      listOf(
        "io.grpc.internal.PickFirstLoadBalancerProvider",
        "io.grpc.util.SecretRoundRobinLoadBalancerProvider\$Provider",
        "io.grpc.util.OutlierDetectionLoadBalancerProvider",
        "io.grpc.util.RandomSubsettingLoadBalancerProvider",
      ).joinToString("\n") + "\n"
    )
    temporaryDir.resolve("grpc-fix")
  })
}

// Package roots the published fat jar may define as-is. Everything else must be relocated or excluded:
// the IDE loads this jar in a plugin classloader, and a second copy of a platform class breaks linkage.
val allowedJarRoots = listOf(
  "org/jetbrains/ifed/", // our own code, including org/jetbrains/ifed/shaded
  // native or Unsafe-bound: relocation breaks library/resource lookup by package path
  // (com/sun/jna and oshi are absent on purpose — see platformProvidedGroups; keeping them out of this list
  // makes checkShadowJarRoots fail if either exclusion ever silently stops working)
  "com/kenai/", "jnr/", "net/openhft/", "software/chronicle/",
  // annotations only, never instantiated, so a duplicate cannot constrain linkage
  "android/annotation/", "javax/annotation/", "org/codehaus/mojo/", "org/intellij/",
  "org/jetbrains/annotations/", "org/jspecify/",
  // plain JVM libraries the IDE also ships: relocate them once an agent run confirms it is safe
  "com/google/", "io/grpc/", "io/ktor/", "io/netty/", "io/perfmark/", "net/logstash/",
  "org/apache/commons/", "org/objectweb/", "org/yaml/",
)

val checkShadowJarRoots by tasks.registering {
  val jarFile = tasks.shadowJar.flatMap { it.archiveFile }
  val allowed = allowedJarRoots
  inputs.file(jarFile)
  doLast {
    val jar = jarFile.get().asFile
    val offenders = ZipFile(jar).use { zip ->
      zip.entries().asSequence()
        .map { it.name }
        .filter { it.endsWith(".class") && !it.startsWith("META-INF/") && allowed.none(it::startsWith) }
        .map { it.substringBeforeLast('/') }
        .distinct().sorted().toList()
    }
    check(offenders.isEmpty()) {
      "${jar.name} bundles unrelocated packages: ${offenders.joinToString(", ")}. " +
      "Relocate them in shadowJar, or add the root to allowedJarRoots if a duplicate is provably harmless."
    }
  }
}

tasks.shadowJar { finalizedBy(checkShadowJarRoots) }

val sourcesJar by tasks.registering(Jar::class) {
  archiveClassifier.set("sources")
  from(sourceSets.main.map { it.allSource })
}

publishing {
  publications {
    create<MavenPublication>("ifed") {
      artifact(tasks.shadowJar) {
        classifier = ""  // publish the fat jar without classifier
      }
      artifact(sourcesJar)
      val uniqueName = path.substring(1).replace(":", "-")
      artifactId = uniqueName.ifEmpty { rootProject.name }
    }
  }

  repositories {
    maven {
      name = "space-intellij-dependencies"
      url = uri("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
      credentials {
        username =
          System.getenv("SPACE_MAVEN_USERNAME") ?: project.findProperty("space.maven.username") as String? ?: ""
        password =
          System.getenv("SPACE_MAVEN_PASSWORD") ?: project.findProperty("space.maven.password") as String? ?: ""
      }
    }
  }
}
