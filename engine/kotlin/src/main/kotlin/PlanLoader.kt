package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlin.reflect.KFunction
import kotlin.reflect.jvm.kotlinFunction

class PlanLoader(plan: ByteString) {
  private val classLoader = BytecodeClassLoader(this::class.java.classLoader)
  private val classes: Map<String, Class<*>>

  init {
    val bytes = plan.toByteArray()
    if (bytes.size < 2 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) {
      throw IllegalArgumentException("Plan must be a JAR file (detected invalid format)")
    }

    classes = classLoader.loadClassesFromJar(bytes)
  }

  fun getFunction(name: String): KFunction<*> {
    for ((_, clazz) in classes) {
      val javaMethod = try {
        clazz.declaredMethods.find { method ->
          method.name == name && java.lang.reflect.Modifier.isStatic(method.modifiers)
        }
      } catch (_: SecurityException) {
        null
      }

      javaMethod?.kotlinFunction?.let { return it }
    }

    val allFreeFunctions = classes.flatMap { (className, clazz) ->
      try {
        clazz.declaredMethods
          .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }
          .map { "$className.${it.name}" }
      } catch (_: SecurityException) {
        emptyList()
      }
    }

    throw IllegalArgumentException(
      "Function '$name' not found in plan. Available classes: ${classes.keys}\n" +
        "Available top-level functions: $allFreeFunctions"
    )
  }
}
