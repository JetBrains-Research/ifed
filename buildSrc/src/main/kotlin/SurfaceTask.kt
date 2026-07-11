package buildsrc

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

// Registers `surface`: writes this component's versioning surface JSON for ./version. Four inputs, max severity:
//  - own api (public symbols; re-exposed api deps too)                 -> detailed diff -> remove/change=major, add=minor
//  - own impl (a hash of this module's own src/main)                   -> boolean       -> changed=patch
//  - impl deps (the transitive bundled closure, each a surface-hash)   -> boolean       -> changed=patch
//  - re-exposed third-party                                            -> its own semver
// alsoBundle: extra project paths whose transitive runtime closure is folded into the assembly (e.g. an
//   embedded fat-jar the classpath scan can't see).
// extraPartsFile: a `{structural, assembly}` JSON of caller-computed parts merged into THIS surface — for a
//   same-module contract Gradle can't reflect (the native op/class registry parsed from C++).
// extraAssemblyContent: name -> a task-output file provider whose trimmed content is an assembly value, read
//   FRESH at execution (the provider carries its producer, so it's built first) — for a bundled native
//   artifact referenced by its content-hash (e.g. agent -> the pytorch bridge's bridge-version.txt).
fun Project.registerSurfaceTask(
    alsoBundle: List<String> = emptyList(),
    extraPartsFile: Provider<RegularFile>? = null,
    extraAssemblyContent: Map<String, Provider<File>> = emptyMap(),
) {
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
        description = "Write this component's versioning surface (api + own-impl hash + bundled closure) to build/surface.json."
        dependsOn("compileKotlin")  // compiled classes only — NOT `classes`, whose processResources may build native resources
        if (extraPartsFile != null) dependsOn(extraPartsFile)  // build whatever produces the merged parts
        extraAssemblyContent.values.forEach { dependsOn(it) }  // build the producers of the referenced content-hash files
        val ownDirs = main.output.classesDirs.files.toList()
        // own-impl signal: any of this module's own source (kotlin AND cpp) -> patch. Read fresh in doLast;
        // freshness relies on outputs.upToDateWhen{false} below (the probe always re-runs), not on input tracking.
        val srcDir = proj.file("src/main")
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
        val extBase = bundledExternal.toList()
        val extraContent = extraAssemblyContent   // captured (name -> Provider<File>)
        val epFile = extraPartsFile
        val outFile = proj.layout.buildDirectory.file("surface.json")
        outputs.file(outFile)             // written to a file (not stdout) so build noise can't corrupt the JSON
        outputs.upToDateWhen { false }    // a probe must always reflect current state, never cache
        doLast {
            // read fresh at execution: bundled native content-hashes referenced by this component (e.g. the bridge).
            val extFromFiles = extraContent.map { (k, p) -> k to (p.orNull?.readText()?.trim() ?: "none") }
            outFile.get().asFile.writeText(
                SurfaceProbe.json(apiRoots, cpFiles, "org.jetbrains.ifed", extBase + extFromFiles, projList,
                    curVersion, reexposedExt, SurfaceProbe.hashDir(srcDir), epFile?.orNull?.asFile)
            )
        }
    }
}
