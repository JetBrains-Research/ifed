package buildsrc

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

// Registers `surface`: writes this component's versioning surface JSON (api public symbols + bundled deps) for ./version.
fun Project.registerSurfaceTask() {
    val proj = this  // captured for use inside tasks.register {}, where `this` rebinds to Task
    requireNotNull(proj.configurations.findByName("api")) {
        "registerSurfaceTask() needs an 'api' configuration — apply the kotlin-jvm / java-library plugin first"
    }
    val apiSurface: Configuration = proj.configurations.create("apiSurface") {
        isCanBeConsumed = false
        isCanBeResolved = true
        extendsFrom(proj.configurations.getByName("api"))  // transitive api-scoped (re-exposed) closure = consumer ABI
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, proj.objects.named(Usage::class.java, Usage.JAVA_API))
            attribute(Category.CATEGORY_ATTRIBUTE, proj.objects.named(Category::class.java, Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, proj.objects.named(LibraryElements::class.java, LibraryElements.JAR))
        }
    }
    val main = proj.extensions.getByType(SourceSetContainer::class.java).getByName("main")
    proj.tasks.register("surface") {
        group = "versioning"
        description = "Write this component's versioning surface (api public symbols + bundled deps) to build/surface.json."
        dependsOn("classes")
        val ownDirs = main.output.classesDirs.files.toList()
        val cpFiles = main.runtimeClasspath.files.toList()
        val implDeps = proj.configurations.getByName("implementation").dependencies
        val apiProjectJars = mutableListOf<File>()          // re-exposed internal jars -> reflected into `api`
        val reexposedExt = mutableListOf<Pair<String, String>>()  // re-exposed third-party -> `reexposed`
        apiSurface.incoming.artifacts.artifacts.forEach { art ->
            when (val id = art.id.componentIdentifier) {
                is ProjectComponentIdentifier -> apiProjectJars.add(art.file)
                is ModuleComponentIdentifier -> reexposedExt.add("${id.group}:${id.module}" to id.version)
                else -> {}
            }
        }
        val apiRoots = ownDirs + apiProjectJars
        val implProjectPaths = implDeps.filterIsInstance<ProjectDependency>().map { it.path }
        // TODO(prototype): BOM/catalog-managed impl deps -> "managed".
        val implExternal = implDeps.filterIsInstance<ExternalModuleDependency>()
            .map { "${it.group}:${it.name}" to (it.version ?: "managed") }
        val versionsDir = proj.rootProject.file("versions")
        val curVersion = proj.version.toString()
        val outFile = proj.layout.buildDirectory.file("surface.json")
        outputs.file(outFile)             // written to a file (not stdout) so build noise can't corrupt the JSON
        outputs.upToDateWhen { false }    // a probe must always reflect current state, never cache
        doLast {
            outFile.get().asFile.writeText(
                SurfaceProbe.json(apiRoots, cpFiles, "org.jetbrains.ifed",
                    implExternal, implProjectPaths, versionsDir, curVersion, reexposedExt)
            )
        }
    }
}
