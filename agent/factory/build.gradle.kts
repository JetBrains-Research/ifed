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

val agentAbiVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

tasks.processResources {
  from(bridgeVersion)
  from(agentAbiVersion)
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
  agentAbiVersion(project(path = ":engine:pytorch:agent", configuration = "agentAbiVersionElements"))

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":assigner:api:http"))
}

val nativeBridgeDir = project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs")
val tierNeedsNative = extra["ifedTierNeedsNative"] as Boolean

tasks.test {
  if (tierNeedsNative) dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
  systemProperty("pytorch.agent.bridge.path", nativeBridgeDir.get().asFile.absolutePath)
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
  // plugin classloader can then never link ("Unable to locate JNA native support library"). Chronicle Queue
  // drags it in transitively (net.openhft:posix -> jna-platform -> jna), so this stays necessary even though
  // no agent code calls JNA directly any more.
  "net.java.dev.jna",
  // oshi needs no entry here: the native-backed probes live behind interfaces in :agent:api, implemented in
  // :agent:hive for the fleet, and by the embedder for an IDE. Nothing on this jar's classpath depends on
  // oshi, and `allowedJarRoots` omits `oshi/` so checkShadowJarRoots fails if that ever changes.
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
    val repositoryUrl = providers.environmentVariable("IFED_MAVEN_REPOSITORY_URL").orNull
      ?: project.findProperty("ifed.maven.repository.url") as String?
    if (repositoryUrl != null) {
      maven {
        name = "ifed-hosted"
        url = uri(repositoryUrl)
        credentials {
          username =
            System.getenv("SPACE_MAVEN_USERNAME") ?: project.findProperty("space.maven.username") as String? ?: ""
          password =
            System.getenv("SPACE_MAVEN_PASSWORD") ?: project.findProperty("space.maven.password") as String? ?: ""
        }
      }
    }
  }
}
