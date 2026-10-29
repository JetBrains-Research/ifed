import java.util.zip.ZipFile
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.publish.tasks.GenerateModuleMetadata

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
  from(rootProject.file("LICENSE")) { into("META-INF/ifed") }
  from(project.file("THIRD_PARTY_NOTICES.txt")) { into("META-INF/ifed") }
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
  // Maven publications use the shaded JAR.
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
  from(rootProject.file("LICENSE")) { into("META-INF/ifed") }
  from(project.file("THIRD_PARTY_NOTICES.txt")) { into("META-INF/ifed") }
}

val sdkDocs by tasks.registering {
  val output = layout.buildDirectory.file("generated/sdk-docs/index.html")
  outputs.file(output)
  doLast {
    val index = output.get().asFile
    index.parentFile.mkdirs()
    index.writeText("""<!doctype html><html lang="en"><meta charset="utf-8"><title>IFED Agent SDK</title><h1>IFED Agent SDK</h1><p>See <a href="https://github.com/JetBrains-Research/ifed/blob/main/docs/dev/agent-sdk.md">the SDK guide</a> and <a href="https://github.com/JetBrains-Research/ifed/tree/main/agent/factory/src/main/kotlin">Kotlin sources</a>.</p></html>""")
  }
}

val javadocJar by tasks.registering(Jar::class) {
  archiveClassifier.set("javadoc")
  dependsOn(sdkDocs)
  from(layout.buildDirectory.dir("generated/sdk-docs"))
  from(rootProject.file("LICENSE")) { into("META-INF/ifed") }
  from(project.file("THIRD_PARTY_NOTICES.txt")) { into("META-INF/ifed") }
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
    create<MavenPublication>("central") {
      groupId = "org.jetbrains.ifed"
      artifactId = "agent-sdk"
      artifact(tasks.shadowJar) { classifier = "" }
      artifact(sourcesJar)
      artifact(javadocJar)
      val hostDependencies = listOf(
        "ch.qos.logback:logback-classic:1.5.26",
        "ch.qos.logback:logback-core:1.5.26",
        "net.java.dev.jna:jna:5.5.0",
        "net.java.dev.jna:jna-platform:5.5.0",
        "org.jetbrains.kotlin:kotlin-reflect:2.2.20",
        "org.jetbrains.kotlin:kotlin-stdlib:2.2.20",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2",
        "org.jetbrains.kotlinx:kotlinx-coroutines-slf4j:1.10.2",
        "org.jetbrains.kotlinx:kotlinx-datetime-jvm:0.6.2",
        "org.jetbrains.kotlinx:kotlinx-io-bytestring-jvm:0.8.0",
        "org.jetbrains.kotlinx:kotlinx-io-core-jvm:0.8.0",
        "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.9.0",
        "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.9.0",
        "org.jetbrains.kotlinx:kotlinx-serialization-protobuf-jvm:1.9.0",
        "org.slf4j:slf4j-api:2.0.17",
      )
      pom {
        name.set("IFED Agent SDK")
        description.set("JVM client SDK for participating in IFED federated computations")
        url.set("https://github.com/JetBrains-Research/ifed")
        licenses {
          license {
            name.set("Apache License, Version 2.0")
            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            distribution.set("repo")
          }
        }
        developers {
          developer {
            id.set("ifed")
            name.set("IFED contributors")
            url.set("https://github.com/JetBrains-Research/ifed/graphs/contributors")
          }
        }
        scm {
          connection.set("scm:git:https://github.com/JetBrains-Research/ifed.git")
          developerConnection.set("scm:git:ssh://git@github.com/JetBrains-Research/ifed.git")
          url.set("https://github.com/JetBrains-Research/ifed")
        }
        withXml {
          val dependencies = asNode().appendNode("dependencies")
          hostDependencies.forEach { coordinate ->
              val (group, module, version) = coordinate.split(":")
              val dependency = dependencies.appendNode("dependency")
              dependency.appendNode("groupId", group)
              dependency.appendNode("artifactId", module)
              dependency.appendNode("version", version)
              dependency.appendNode("scope", "compile")
          }
        }
      }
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

tasks.withType<GenerateModuleMetadata>().configureEach {
  if (name == "generateMetadataFileForCentralPublication") enabled = false
}

tasks.withType<PublishToMavenRepository>().configureEach {
  if (publication.name == "central" && repository.name == "space-intellij-dependencies") enabled = false
}
