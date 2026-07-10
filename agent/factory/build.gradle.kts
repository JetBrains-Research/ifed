plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.shadowJar)
  `maven-publish`
}

// Version = the derived snapshot (source of truth); agent/VERSION is only the bootstrap seed for the first snapshot.
version = buildsrc.SurfaceProbe.snapshotVersion(rootProject.file("versions/agent.json"))
  ?: file("$projectDir/../VERSION").readText().trim()

val bridgeVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// Resolvable view of the transitive api-scoped (re-exposed) closure — the consumer-visible ABI.
val apiSurface: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  extendsFrom(configurations.getByName("api"))
  attributes {
    attribute(org.gradle.api.attributes.Usage.USAGE_ATTRIBUTE, objects.named(org.gradle.api.attributes.Usage::class.java, org.gradle.api.attributes.Usage.JAVA_API))
    attribute(org.gradle.api.attributes.Category.CATEGORY_ATTRIBUTE, objects.named(org.gradle.api.attributes.Category::class.java, org.gradle.api.attributes.Category.LIBRARY))
    attribute(org.gradle.api.attributes.LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(org.gradle.api.attributes.LibraryElements::class.java, org.gradle.api.attributes.LibraryElements.JAR))
  }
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

// Versioning probe: emits this component's surface JSON (api + assembly) for `./version`.
tasks.register("surface") {
  group = "versioning"
  description = "Write the agent's versioning surface (api public symbols + bundled deps) to build/surface.json."
  dependsOn("classes")
  val ownDirs = sourceSets["main"].output.classesDirs.files.toList()
  val cpFiles = sourceSets["main"].runtimeClasspath.files.toList()
  val implDeps = configurations.getByName("implementation").dependencies
  // Transitive api-closure (consumer ABI): internal jars reflected into `api`, external coords into `reexposed`.
  val apiProjectJars = mutableListOf<File>()
  val reexposedExt = mutableListOf<Pair<String, String>>()
  apiSurface.incoming.artifacts.artifacts.forEach { art ->
    when (val id = art.id.componentIdentifier) {
      is org.gradle.api.artifacts.component.ProjectComponentIdentifier -> apiProjectJars.add(art.file)
      is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> reexposedExt.add("${id.group}:${id.module}" to id.version)
      else -> {}
    }
  }
  val apiRoots = ownDirs + apiProjectJars
  val implProjectPaths = implDeps.filterIsInstance<org.gradle.api.artifacts.ProjectDependency>().map { it.path }
  // TODO(prototype): BOM/catalog-managed impl deps -> "managed".
  val implExternal = implDeps.filterIsInstance<org.gradle.api.artifacts.ExternalModuleDependency>()
    .map { "${it.group}:${it.name}" to (it.version ?: "managed") }
  val versionsDir = rootProject.file("versions")
  val curVersion = version.toString()  // snapshot version (or agent/VERSION on first seed)
  val outFile = layout.buildDirectory.file("surface.json")
  outputs.file(outFile)  // written to a file (not stdout) so build noise can't corrupt the JSON
  outputs.upToDateWhen { false }  // a probe must always reflect current state, never cache
  doLast {
    outFile.get().asFile.writeText(buildsrc.SurfaceProbe.json(apiRoots, cpFiles, "org.jetbrains.ifed",
      implExternal, implProjectPaths, versionsDir, curVersion, reexposedExt))
  }
}
