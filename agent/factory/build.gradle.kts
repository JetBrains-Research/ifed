plugins {
  id("buildsrc.convention.kotlin-jvm")
  `maven-publish`
}

// Collect all transitive project dependencies
fun collectDependencies(projectPath: String, visited: MutableSet<String> = mutableSetOf()): Set<String> {
  if (projectPath in visited) return emptySet()
  visited.add(projectPath)

  val targetProject = rootProject.findProject(projectPath) ?: return emptySet()

  // Collect from both implementation and api configurations
  listOf("implementation", "api").forEach { configName ->
    targetProject.configurations.findByName(configName)?.allDependencies?.forEach { dep ->
      if (dep is ProjectDependency) {
        collectDependencies(dep.path, visited)
      }
    }
  }

  return visited
}

// Apply publishing to agent:factory and all its dependencies
val publishModules = collectDependencies(project.path)

publishModules.forEach { modulePath ->
  rootProject.findProject(modulePath)?.let { targetProject ->
    targetProject.plugins.apply("maven-publish")

    targetProject.afterEvaluate {
      extensions.configure<PublishingExtension>("publishing") {
        publications {
          create<MavenPublication>("ifed") {
            from(components["java"])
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
    }
  }
}

val bridgeVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

tasks.processResources {
  from(bridgeVersion)
}

dependencies {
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
