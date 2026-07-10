package buildsrc

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.util.zip.ZipFile

/** Emits a component's versioning surface JSON (see `./version`): an `api` facet (public
 *  symbol names, read via non-initializing reflection so native/static init never runs) plus
 *  an `assembly` facet (bundled dependency versions). */
object SurfaceProbe {

  fun json(apiRoots: List<File>, classpath: List<File>, packagePrefix: String,
           externalDeps: List<Pair<String, String>>, projectDeps: List<String>,
           versionsDir: File, currentVersion: String,
           reexposedExternal: List<Pair<String, String>>): String {
    val surface = LinkedHashMap<String, Any>()
    surface.putAll(reflectApi(apiRoots, classpath, packagePrefix))
    if (reexposedExternal.isNotEmpty())  // api-scoped third-party: re-exposed, classified by its own semver
      surface["reexposed"] = mapOf("kind" to "reexposed", "deps" to reexposedExternal.toMap().toSortedMap())
    surface["assembly"] = mapOf("kind" to "assembly",
      "deps" to assembly(externalDeps, projectDeps, versionsDir))
    surface["\$version"] = currentVersion  // reserved: used only to seed the first snapshot (migration from a hand-typed VERSION)
    return JsonOutput.toJson(surface)
  }

  /** Version from a component's snapshot, or null if not yet seeded (used to close the VERSION loop). */
  fun snapshotVersion(snapshot: File): String? =
    if (snapshot.isFile) (JsonSlurper().parse(snapshot) as? Map<*, *>)?.get("version")?.toString() else null

  // apiRoots = own class dirs + the jars of api-scoped (re-exposed) deps: the consumer-visible ABI.
  private fun reflectApi(apiRoots: List<File>, classpath: List<File>, prefix: String): Map<String, Any> {
    val urls = (classpath + apiRoots).filter { it.exists() }.map { it.toURI().toURL() }.toTypedArray()
    val parts = sortedMapOf<String, Any>()
    URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->  // close: don't leak file handles in the daemon
      for (root in apiRoots) {
        for (name in classNames(root)) {
          if (!name.startsWith(prefix) || '$' in name) continue  // top-level ifed classes only for basic api
          try {
            val c = Class.forName(name, false, loader)  // initialize=false: no static/native init
            if (!Modifier.isPublic(c.modifiers)) continue
            val members = sortedMapOf<String, Any>()
            c.declaredMethods.filter {
              Modifier.isPublic(it.modifiers) && !it.isSynthetic &&
                !it.name.matches(Regex("component\\d+")) && it.name != "copy"  // drop data-class-generated noise
            }.forEach {  // required only if abstract: adding an interface/abstract method breaks implementors; a concrete one is additive
              members[it.name] = mapOf("type" to "method", "required" to Modifier.isAbstract(it.modifiers))
            }
            c.declaredFields.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
              .forEach { members.putIfAbsent(it.name, mapOf("type" to "field", "required" to false)) }  // adding a field is additive; don't clobber a same-named method
            parts[name] = mapOf("kind" to "structural", "members" to members)
          } catch (t: Throwable) {
            System.err.println("surface: skipped $name (${t.javaClass.simpleName})")
          }
        }
      }
    }
    return parts
  }

  private fun classNames(root: File): List<String> = when {
    root.isDirectory -> root.walkTopDown().filter { it.isFile && it.extension == "class" }
      .map { it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.') }.toList()
    root.isFile && root.extension == "jar" -> ZipFile(root).use { zf ->
      zf.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }
        .map { it.removeSuffix(".class").replace('/', '.') }.toList()
    }
    else -> emptyList()
  }

  private fun assembly(external: List<Pair<String, String>>, projects: List<String>,
                       versionsDir: File): Map<String, String> {
    val deps = sortedMapOf<String, String>()
    external.forEach { (coord, ver) -> deps[coord] = ver }
    projects.forEach { path ->
      val slug = path.removePrefix(":").replace(":", "-")
      val vf = File(versionsDir, "$slug.json")
      deps[path] = if (vf.exists()) ((JsonSlurper().parse(vf) as Map<*, *>)["version"]?.toString() ?: "internal") else "internal"
    }
    return deps
  }
}
