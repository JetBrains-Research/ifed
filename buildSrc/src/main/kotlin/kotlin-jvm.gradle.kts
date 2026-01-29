package buildsrc.convention

import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar
import org.gradle.api.artifacts.ProjectDependency

plugins {
  kotlin("jvm")
  id("org.jetbrains.kotlin.plugin.noarg")
  `maven-publish`
}

group = "org.jetbrains.ifed"
version = "0.0.9"

kotlin {
  jvmToolchain(17)
}

repositories {
  mavenCentral()
  maven {
    url = uri("https://packages.jetbrains.team/maven/p/fed/maven")
  }
}

// Centralize gRPC version alignment for all modules applying this convention plugin.
// This imports io.grpc:grpc-bom as an implementation platform, ensuring consistent
// versions of all io.grpc artifacts pulled transitively (e.g., via Temporal SDK).
dependencies {
  // Using explicit coordinate here because version catalogs are not accessible in buildSrc precompiled plugins
  add("implementation", platform("io.grpc:grpc-bom:1.65.1"))
}

/// Workaround for old-known Gradle bug with cyclic dependencies with the same-named modules:
// @see https://github.com/gradle/gradle/issues/847#issuecomment-1159365667
val subGroup = path.substring(1).replace(":", ".")
group = if (subGroup.isNotEmpty()) "org.jetbrains.ifed.$subGroup" else "org.jetbrains.ifed"
val uniqueName = path.substring(1).replace(":", "-")

// Ensure unique artifact (JAR) names across all subprojects to avoid collisions in distributions
// like Application's lib/ where all runtime JARs are flattened. We derive the archive base name
// from the Gradle path (":" -> "-") so that, e.g., ":driver:server" becomes "driver-server".
// This resolves duplicate filenames such as "server-1.0.0.jar" that previously collided.
tasks.withType<Jar>().configureEach {
  archiveBaseName.set(uniqueName.ifEmpty { rootProject.name })
}

noArg {
  annotation("org.jetbrains.ifed.common.std.NoArg")
}

tasks.withType<Test>().configureEach {
  systemProperty("testcontainers.reuse.enable", "true")
  useJUnitPlatform()
  testLogging {
    events(
      TestLogEvent.FAILED,
      TestLogEvent.PASSED,
      TestLogEvent.SKIPPED
    )
  }
}


// Only publish agent:core and its dependencies
val publishRootModule = ":agent:core"

// Compute transitive dependencies dynamically
fun computePublishModules(): Set<String> {
  val modules = mutableSetOf<String>()

  fun collectDependencies(projectPath: String) {
    if (projectPath in modules) return
    modules.add(projectPath)

    val targetProject = rootProject.findProject(projectPath) ?: return

    // Collect from both implementation and api configurations
    listOf("implementation", "api").forEach { configName ->
      targetProject.configurations.findByName(configName)?.allDependencies?.forEach { dep ->
        if (dep is ProjectDependency) {
          collectDependencies(dep.path)
        }
      }
    }
  }

  collectDependencies(publishRootModule)
  return modules
}

val publishModules by lazy { computePublishModules() }

if (path in publishModules) {
  publishing {
    publications {
      create<MavenPublication>("ifed") {
        from(components["java"])
        artifactId = uniqueName.ifEmpty { rootProject.name }
      }
    }

    repositories {
      maven {
        name = "space-intellij-dependencies"
        url = uri("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
        credentials {
          username = System.getenv("SPACE_MAVEN_USERNAME") ?: project.findProperty("space.maven.username") as String? ?: ""
          password = System.getenv("SPACE_MAVEN_PASSWORD") ?: project.findProperty("space.maven.password") as String? ?: ""
        }
      }
    }
  }
}
