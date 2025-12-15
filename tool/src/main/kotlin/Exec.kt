package org.jetbrains.ifed.tool

/*
class Exec : BaseCommand("exec", "Execute Kotlin script federatively") {
  //val script by argument(ArgType.String, fullName = "script")
  //val context by option(ArgType.String, fullName = "context", shortName = "c")
  override fun execute() {
    /*val engine = ScriptEngineManager().getEngineByExtension("kts")
    engine.put("user", "Alice")
    val code = File(script).readText()

    val result = engine.eval(code)
    println("result: $result")
*/
    execyura()
    // traverse context dir if it is and put all the kt, kts, java files into string, excluding script
  }
}

fun execyura() {
  // JNI threads often lack a TCCL, which breaks ServiceLoader discovery used by ScriptEngineManager
  val currentThread = Thread.currentThread()
  val originalClassLoader = currentThread.contextClassLoader
  currentThread.contextClassLoader = Exec::class.java.classLoader

  try {
    val engine = ScriptEngineManager().getEngineByExtension("kts")
      ?: throw IllegalStateException("Kotlin script engine ('kts') not found. Check shadowJar merging.")

    engine.put("user", "Alice")
    val code = File("/Users/yuraaka/work/ifed/tool/data/script/main.kts").readText()

    val result = engine.eval(code)
    println("result: $result")
  } finally {
    currentThread.contextClassLoader = originalClassLoader
  }
}

class MyJni {
  fun run() {
    println("Hello from JNI")
    execyura()
  }
}
*/

// ifed new task123 -> creates dir task123, inside task.yaml, Task.kt with template
// ifed exec task123 --driver localhost:1234 // searches directory and spec
