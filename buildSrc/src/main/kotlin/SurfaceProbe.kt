package buildsrc

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.util.zip.ZipFile

/** Emits a component's versioning surface JSON (see `./version`): an `api` facet (public symbol names, read
 *  via non-initializing reflection so native/static init never runs), a `reexposed` facet (api-scoped
 *  third-party deps), an `assembly` facet (the transitive bundled closure — internal modules as surface-hashes,
 *  third-party as versions), and any caller-merged first-class `structural` parts (extraParts — e.g. a native
 *  op/class registry that can't be reflected). */
object SurfaceProbe {

  fun json(apiRoots: List<File>, classpath: List<File>, packagePrefix: String,
           assemblyExternal: List<Pair<String, String>>, assemblyProjects: List<Pair<String, File>>,
           currentVersion: String, reexposedExternal: List<Pair<String, String>>): String {
    // One classloader over the full runtime closure: reflect the api facet AND surface-hash each bundled module.
    val urls = (classpath + apiRoots + assemblyProjects.map { it.second })
      .filter { it.exists() }.map { it.toURI().toURL() }.toTypedArray()
    val surface = LinkedHashMap<String, Any>()
    URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->  // close: don't leak file handles in the daemon
      surface.putAll(reflectRoots(apiRoots, loader, packagePrefix))
      if (reexposedExternal.isNotEmpty())  // api-scoped third-party: re-exposed, classified by its own semver
        surface["reexposed"] = mapOf("kind" to "reexposed", "deps" to reexposedExternal.toMap().toSortedMap())
      val deps = sortedMapOf<String, String>()
      assemblyExternal.forEach { (coord, ver) -> deps[coord] = ver }  // transitive third-party: coord -> resolved version
      assemblyProjects.forEach { (path, jar) ->                       // transitive internal module: path -> surface-hash
        deps[path] = moduleHash(reflectRoots(listOf(jar), loader, packagePrefix))
      }
      surface["assembly"] = mapOf("kind" to "assembly", "deps" to deps)
    }
    surface["\$version"] = currentVersion  // reserved: used only to seed the first snapshot
    return JsonOutput.toJson(surface)
  }

  private fun moduleHash(parts: Map<String, Any>): String {  // stable 12-hex digest of a bundled module's reflected surface
    val md = java.security.MessageDigest.getInstance("SHA-256")
    md.update(JsonOutput.toJson(parts).toByteArray())
    return md.digest().joinToString("") { "%02x".format(it) }.take(12)
  }

  /** Version from a component's snapshot, or null if not yet seeded (used to close the VERSION loop). */
  fun snapshotVersion(snapshot: File): String? =
    if (snapshot.isFile) (JsonSlurper().parse(snapshot) as? Map<*, *>)?.get("version")?.toString() else null

  /** Emit a full surface JSON for a component we can't reflect (e.g. a native op/class registry parsed from
   *  source). `parts` = partName -> (memberName -> signature): a signature change flips the member's `type`,
   *  so it classifies as breaking; add=additive, remove=breaking. `assembly` = bundled deps (patch). */
  fun structuralSurfaceJson(parts: Map<String, Map<String, String>>, assembly: Map<String, String>,
                            currentVersion: String): String {
    val surface = LinkedHashMap<String, Any>()
    parts.toSortedMap().forEach { (part, members) ->
      surface[part] = mapOf("kind" to "structural",
        "members" to members.toSortedMap().mapValues { mapOf("type" to it.value, "required" to false) })
    }
    surface["assembly"] = mapOf("kind" to "assembly", "deps" to assembly.toSortedMap())
    surface["\$version"] = currentVersion  // reserved: seeds the first snapshot only
    return JsonOutput.toJson(surface)
  }

  // Reflect the roots' public `prefix` classes with a shared loader (caller owns the loader lifecycle) —
  // used both for the api facet (own + re-exposed jars) and to surface-hash each bundled module.
  private fun reflectRoots(roots: List<File>, loader: ClassLoader, prefix: String): Map<String, Any> {
    val parts = sortedMapOf<String, Any>()
    for (root in roots) {
      for (name in classNames(root)) {
        if (!name.startsWith(prefix) || '$' in name) continue  // top-level ifed classes only
        try {
          val c = Class.forName(name, false, loader)  // initialize=false: no static/native init
          if (!Modifier.isPublic(c.modifiers)) continue
          val members = sortedMapOf<String, Any>()
          c.declaredMethods.filter {
            Modifier.isPublic(it.modifiers) && !it.isSynthetic &&
              !it.name.matches(Regex("component\\d+")) && it.name != "copy"  // drop data-class-generated noise
          }.forEach {  // required only if abstract: adding an abstract method breaks implementors; a concrete one is additive
            members[it.name] = mapOf("type" to "method", "required" to Modifier.isAbstract(it.modifiers))
          }
          c.declaredFields.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
            .forEach { members.putIfAbsent(it.name, mapOf("type" to "field", "required" to false)) }  // adding a field is additive
          parts[name] = mapOf("kind" to "structural", "members" to members)
        } catch (t: Throwable) {
          System.err.println("surface: skipped $name (${t.javaClass.simpleName})")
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

}
