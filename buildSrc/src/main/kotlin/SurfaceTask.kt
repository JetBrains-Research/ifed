package buildsrc

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

// Registers `surface`: writes this component's versioning surface JSON for ./version — the `api`/`reexposed`
// facets (the re-exposed public ABI) plus an `assembly` facet built from the RESOLVED, TRANSITIVE Gradle
// closure (each internal module -> a surface-hash, each third-party -> its resolved version). There is no
// hand-declared dependency graph: the graph IS Gradle's, so a change in anything a component bundles ripples
// into its version automatically.
// alsoBundle: extra project paths whose transitive runtime closure is also folded in — for modules bundled
// OUTSIDE the classpath (e.g. an embedded fat-jar) that resolution would otherwise never see.
// extraAssembly: static bundled-dep entries added to the assembly facet — for a same-module artifact Gradle
// can't model (e.g. agent-pytorch/agent referencing the native `pytorch-bridge` component's version).
fun Project.registerSurfaceTask(alsoBundle: List<String> = emptyList(), extraAssembly: Map<String, String> = emptyMap()) {
    val proj = this  // captured for use inside tasks.register {}, where `this` rebinds to Task
    requireNotNull(proj.configurations.findByName("api")) {
        "registerSurfaceTask() needs an 'api' configuration — apply the kotlin-jvm / java-library plugin first"
    }
    fun resolvable(name: String, usage: String): Configuration = proj.configurations.create(name) {
        isCanBeConsumed = false
        isCanBeResolved = true
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, proj.objects.named(Usage::class.java, usage))
            attribute(Category.CATEGORY_ATTRIBUTE, proj.objects.named(Category::class.java, Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, proj.objects.named(LibraryElements::class.java, LibraryElements.JAR))
        }
    }
    // api-scoped (re-exposed) closure = consumer ABI -> api + reexposed facets.
    val apiSurface = resolvable("apiSurface", Usage.JAVA_API).apply { extendsFrom(proj.configurations.getByName("api")) }
    // optional extra runtime closure bundled outside the classpath (e.g. the embedded sandbox worker jar).
    val bundle = if (alsoBundle.isNotEmpty()) resolvable("surfaceBundle", Usage.JAVA_RUNTIME) else null
    alsoBundle.forEach { proj.dependencies.add("surfaceBundle", proj.dependencies.project(mapOf("path" to it))) }
    val main = proj.extensions.getByType(SourceSetContainer::class.java).getByName("main")
    proj.tasks.register("surface") {
        group = "versioning"
        description = "Write this component's versioning surface (api ABI + transitive bundled closure) to build/surface.json."
        dependsOn("compileKotlin")  // compiled classes only — NOT `classes`, whose processResources may build native resources
        val ownDirs = main.output.classesDirs.files.toList()
        val cpFiles = proj.configurations.getByName("runtimeClasspath").files.toList()  // loader classpath for reflection
        val apiProjectJars = mutableListOf<File>()          // re-exposed internal jars -> reflected into `api`
        val reexposedExt = mutableListOf<Pair<String, String>>()  // re-exposed third-party -> `reexposed`
        apiSurface.incoming.artifacts.artifacts.forEach { art ->
            when (val id = art.id.componentIdentifier) {
                is ProjectComponentIdentifier -> apiProjectJars.add(art.file)
                is ModuleComponentIdentifier -> reexposedExt.add("${id.group}:${id.module}" to id.version)
                else -> {}
            }
        }
        // assembly = the resolved transitive closure (this module's runtime deps + any alsoBundle closure),
        // minus the re-exposed jars (those are already the api/reexposed facets).
        val apiJarSet = apiProjectJars.toSet()
        val bundledProjects = sortedMapOf<String, File>()      // gradle path -> jar (surface-hashed later)
        val bundledExternal = sortedMapOf<String, String>()    // coord -> resolved version
        fun collect(cfg: Configuration) {
            cfg.incoming.artifacts.artifacts.forEach { art ->
                when (val id = art.id.componentIdentifier) {
                    is ProjectComponentIdentifier -> if (art.file !in apiJarSet) bundledProjects[id.projectPath] = art.file
                    is ModuleComponentIdentifier -> bundledExternal["${id.group}:${id.module}"] = id.version
                    else -> {}
                }
            }
        }
        collect(proj.configurations.getByName("runtimeClasspath"))
        bundle?.let { collect(it) }
        val curVersion = proj.version.toString()
        val apiRoots = ownDirs + apiProjectJars
        val projList = bundledProjects.toList()
        val extList = bundledExternal.toList() + extraAssembly.toList()  // + same-module artifacts Gradle can't see (the bridge)
        val outFile = proj.layout.buildDirectory.file("surface.json")
        outputs.file(outFile)             // written to a file (not stdout) so build noise can't corrupt the JSON
        outputs.upToDateWhen { false }    // a probe must always reflect current state, never cache
        doLast {
            outFile.get().asFile.writeText(
                SurfaceProbe.json(apiRoots, cpFiles, "org.jetbrains.ifed", extList, projList, curVersion, reexposedExt)
            )
        }
    }
}
