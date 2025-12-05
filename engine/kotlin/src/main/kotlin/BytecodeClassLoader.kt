package org.jetbrains.ifed.engine.kotlin

import java.io.ByteArrayInputStream
import java.util.jar.JarInputStream

/**
 * Custom ClassLoader that loads classes from JAR archives.
 */
class BytecodeClassLoader(parent: ClassLoader? = null) : ClassLoader(parent) {
  private val loadedClasses = mutableMapOf<String, Class<*>>()

  /**
   * Load multiple classes from a JAR file.
   * @param jarBytes The JAR file bytes
   * @return Map of class names to loaded classes
   */
  fun loadClassesFromJar(jarBytes: ByteArray): Map<String, Class<*>> {
    val classes = mutableMapOf<String, Class<*>>()

    JarInputStream(ByteArrayInputStream(jarBytes)).use { jar ->
      var entry = jar.nextJarEntry
      while (entry != null) {
        if (entry.name.endsWith(".class")) {
          val className = entry.name
            .removeSuffix(".class")
            .replace('/', '.')

          val bytecode = jar.readBytes()
          val clazz = loadedClasses.getOrPut(className) {
            defineClass(className, bytecode, 0, bytecode.size)
          }
          classes[className] = clazz
        }
        entry = jar.nextJarEntry
      }
    }

    return classes
  }

  override fun findClass(name: String): Class<*> {
    return loadedClasses[name] ?: super.findClass(name)
  }
}
