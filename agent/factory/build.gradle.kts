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

// `./version` probe. The engines are bundled in the embedded sandbox worker jar (not on the agent's
// classpath), so fold the worker's transitive closure into the surface — the engines then ripple in
// automatically from Gradle, no hand-maintained list.
// Known gap: a bundled module folds in as a hash of its COMPILED JVM bytecode, so a module's non-JVM parts
// are invisible here. E.g. deleting a `torch.classes.ifed.*` op from torch_library.cpp (or bumping libtorch)
// bumps agent-pytorch — its own surface parses that C++ registry and tracks libtorch — but agent's version
// does NOT move: the engine's compiled Kotlin is unchanged, so the hash agent stores for it is identical.
// Such native-contract changes are versioned on agent-pytorch and gated at runtime, not on the agent build.
// ...and the native bridge (agent-pytorch's pytorch-bridge) — same reason it's invisible above: not JVM,
// not a gradle dep. Reference its component version so a bridge bump ripples into the agent as a patch.
registerSurfaceTask(
  alsoBundle = listOf(":engine:sandbox:agent:service"),
  extraAssembly = mapOf("pytorch-bridge" to (buildsrc.SurfaceProbe.snapshotVersion(rootProject.file("versions/pytorch-bridge.json")) ?: "0.0.0")),
)
