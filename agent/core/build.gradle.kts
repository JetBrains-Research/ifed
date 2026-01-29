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

// Apply publishing to agent:core and all its dependencies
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
              username = System.getenv("SPACE_MAVEN_USERNAME") ?: project.findProperty("space.maven.username") as String? ?: ""
              password = System.getenv("SPACE_MAVEN_PASSWORD") ?: project.findProperty("space.maven.password") as String? ?: ""
            }
          }
        }
      }
    }
  }
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(libs.bundles.ktorClient)
  implementation(libs.apacheCompress)
  implementation(libs.chronicleQueue)
  implementation(project(":assigner:client"))
  implementation(project(":engine:kotlin"))
  implementation(project(":artifactStorage:factory")) // todo: make lighter, agent doesn't need of gcs
  api(project(":dataset:api"))
  api(project(":population"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(libs.mockk)
  testImplementation(kotlin("test"))
}

tasks.test {
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
}
