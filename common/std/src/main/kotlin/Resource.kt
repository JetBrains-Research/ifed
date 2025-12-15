package org.jetbrains.ifed.common.std

fun <T : Any> resource(cls: T, path: String): String {
  return cls.javaClass.classLoader.getResourceAsStream(path)?.bufferedReader()?.readText()
    ?: error("Template not found: $path")
}
