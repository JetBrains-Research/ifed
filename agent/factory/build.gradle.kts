import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.shadowJar)
  `maven-publish`
}

// Version = the derived snapshot (source of truth), written by `./version`.
version = buildsrc.SurfaceProbe.snapshotVersion(rootProject.file("versions/agent.json")) ?: "0.0.0"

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
}

// Dependencies provided by the IntelliJ platform — exclude from shadow jar to avoid classloader conflicts
val platformProvidedGroups = setOf(
  "org.jetbrains.kotlin",
  "org.jetbrains.kotlinx",
  "org.slf4j",
  "ch.qos.logback",
)

tasks.shadowJar {
  // shadowJar is only for publishing (Maven artifact for IntelliJ plugin).
  // Internal modules depend on the standard jar with transitive dependencies.
  archiveClassifier.set("all")
  mergeServiceFiles()
  dependencies {
    exclude { it.moduleGroup in platformProvidedGroups }
  }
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

// `./version` probe. Two bundled things aren't on the agent's classpath: the engines (embedded in the sandbox
// worker jar) and the native pytorch bridge (C++, not a JVM/gradle artifact). Fold the worker closure in via
// `alsoBundle` (engines ripple as jar surface-hashes), and reference the bridge's content-hash
// (bridge-version.txt, an input-tracked gradle task output) so ANY native change patches the agent, same run.
val bridgeVerFile = bridgeVersion.elements.map { it.single().asFile }  // Provider<File>, carries computeBridgeVersion
registerSurfaceTask(
  alsoBundle = listOf(":engine:sandbox:agent:service"),
  extraAssemblyContent = mapOf("pytorch-native" to bridgeVerFile),
)
