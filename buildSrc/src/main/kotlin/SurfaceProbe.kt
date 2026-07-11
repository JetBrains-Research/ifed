package buildsrc

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.util.zip.ZipFile

/** Emits a component's versioning surface JSON (see `./version`): an `api` facet (public symbol names, read
 *  via non-initializing reflection so native/static init never runs) + any caller-merged first-class
 *  `structural` parts (extraParts — e.g. a native op/class registry that can't be reflected), an `impl` facet
 *  (a hash of the module's own source — changed => patch), a `reexposed` facet (api-scoped third-party), and
 *  an `assembly` facet (the transitive bundled closure — internal modules as surface-hashes, third-party as
 *  versions). */
object SurfaceProbe {

  fun json(apiRoots: List<File>, classpath: List<File>, packagePrefix: String,
           assemblyExternal: List<Pair<String, String>>, assemblyProjects: List<Pair<String, File>>,
           currentVersion: String, reexposedExternal: List<Pair<String, String>>,
           ownImplHash: String, extraParts: File? = null): String {
    // One classloader over the full runtime closure: reflect the api facet AND surface-hash each bundled module.
    val urls = (classpath + apiRoots + assemblyProjects.map { it.second })
      .filter { it.exists() }.map { it.toURI().toURL() }.toTypedArray()
    // caller-parsed non-reflectable parts (e.g. the native op/class registry with signatures) to merge in.
    val extra = (if (extraParts != null && extraParts.isFile) JsonSlurper().parse(extraParts) as? Map<*, *> else null) ?: emptyMap<Any, Any>()
    val surface = LinkedHashMap<String, Any>()
    URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->  // close: don't leak file handles in the daemon
      surface.putAll(reflectRoots(apiRoots, loader, packagePrefix))
      (extra["structural"] as? Map<*, *>)?.forEach { (part, members) ->  // merged as first-class api parts (member -> signature)
        surface[part.toString()] = mapOf("kind" to "structural",
          "members" to (members as Map<*, *>).entries
            .associate { it.key.toString() to mapOf("type" to it.value.toString(), "required" to false) }.toSortedMap())
      }
      surface["impl"] = mapOf("kind" to "impl", "hash" to ownImplHash)  // this module's own source changed -> patch
      if (reexposedExternal.isNotEmpty())  // api-scoped third-party: re-exposed, classified by its own semver
        surface["reexposed"] = mapOf("kind" to "reexposed", "deps" to reexposedExternal.toMap().toSortedMap())
      val deps = sortedMapOf<String, String>()
      assemblyExternal.forEach { (coord, ver) -> deps[coord] = ver }  // transitive third-party: coord -> resolved version
      assemblyProjects.forEach { (path, jar) ->                       // transitive internal module: path -> surface-hash
        deps[path] = moduleHash(reflectRoots(listOf(jar), loader, packagePrefix))
      }
      (extra["assembly"] as? Map<*, *>)?.forEach { (k, v) -> deps[k.toString()] = v.toString() }  // caller-supplied bundled deps (libtorch)
      surface["assembly"] = mapOf("kind" to "assembly", "deps" to deps)
    }
    surface["\$version"] = currentVersion  // reserved: used only to seed the first snapshot
    return JsonOutput.toJson(surface)
  }

  /** Serialize caller-computed extra parts to the `{structural, assembly}` shape json(extraParts=…) merges.
   *  `structural` = part -> (member -> signature): a signature change flips the member's `type` => breaking. */
  fun partsJson(structural: Map<String, Map<String, String>>, assembly: Map<String, String>): String =
    JsonOutput.toJson(mapOf(
      "structural" to structural.toSortedMap().mapValues { it.value.toSortedMap() },
      "assembly" to assembly.toSortedMap()))

  private fun moduleHash(parts: Map<String, Any>): String {  // stable 12-hex digest of a bundled module's reflected surface
    val md = java.security.MessageDigest.getInstance("SHA-256")
    md.update(JsonOutput.toJson(parts).toByteArray())
    return md.digest().joinToString("") { "%02x".format(it) }.take(12)
  }

  /** Stable 12-hex digest of a module's own source tree (path + bytes) — the `impl` facet's boolean signal.
   *  Junk (editor/OS artifacts, pycache) is excluded so a stray local file can't perturb the hash. */
  fun hashDir(dir: File): String {
    if (!dir.isDirectory) return "none"
    val md = java.security.MessageDigest.getInstance("SHA-256")
    dir.walkTopDown().filter { f ->
      f.isFile && f.name != ".DS_Store" && !f.name.endsWith(".swp") && !f.name.endsWith("~") && "__pycache__" !in f.path
    }.sortedBy { it.relativeTo(dir).path }.forEach {
      md.update(it.relativeTo(dir).path.replace(File.separatorChar, '/').toByteArray()); md.update(it.readBytes())
    }
    return md.digest().joinToString("") { "%02x".format(it) }.take(12)
  }

  /** Version from a component's snapshot, or null if not yet seeded (used to close the VERSION loop). */
  fun snapshotVersion(snapshot: File): String? =
    if (snapshot.isFile) (JsonSlurper().parse(snapshot) as? Map<*, *>)?.get("version")?.toString() else null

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
