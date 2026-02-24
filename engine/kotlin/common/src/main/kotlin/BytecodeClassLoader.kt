package org.jetbrains.ifed.engine.kotlin.common

import java.io.ByteArrayInputStream
import java.util.jar.JarInputStream

class BytecodeClassLoader(parent: ClassLoader? = null) : ClassLoader(parent) {
  private val loadedClasses = mutableMapOf<String, Class<*>>()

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
