package buildsrc.convention

import org.gradle.api.Project
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.provider.Provider
import org.gradle.internal.os.OperatingSystem

object PlatformDependencies {

  fun Project.tffEngine(): Provider<MinimalExternalModuleDependency> {
    val os = OperatingSystem.current()
    val arch = System.getProperty("os.arch")

    val libraryAlias = when {
      os.isMacOsX && arch == "aarch64" -> "tffEngine-osx-aarch64"
      os.isLinux && arch == "aarch64" -> "tffEngine-linux-aarch64"
      os.isLinux && arch == "amd64" -> "tffEngine-linux-x86_64"
      else -> error("Unsupported platform: ${os.name}-$arch")
    }
    
    return libs.findLibrary(libraryAlias).get()
  }

  private val Project.libs: VersionCatalog
    get() = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")
}
