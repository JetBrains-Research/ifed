package org.jetbrains.ifed.engine.kotlin

import java.io.File
import javax.script.ScriptEngineManager
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.valueParameters

fun main() {
  // Read from resources using classloader
  val scriptContent = object {}.javaClass.getResourceAsStream("/task.kts")
    ?.bufferedReader()
    ?.readText()
    ?.lines()
    ?.filterNot { it.startsWith("#!") }
    ?.joinToString("\n")
    ?: throw IllegalStateException("Could not find task.kts in resources")

  // Use JSR223 Kotlin script engine
  val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  // Compile the script and get the Task class
  println("Compiling script...\n")
  val wrappedScript = """
$scriptContent

// Return the Task class so we can use reflection on it
Task::class
"""

  val result = engine.eval(wrappedScript)

  try {
    // Cast the result to KClass
    val taskClass = result as kotlin.reflect.KClass<*>

    println("Found Task class using reflection")

    // Find the collect function using Kotlin reflection
    val collectFunction = taskClass.declaredMemberFunctions.find { it.name == "collect" }

    if (collectFunction != null) {
      println("\nFunction: ${collectFunction.name}")
      println("\nParameters:")
      collectFunction.valueParameters.forEach { param ->
        println("  - ${param.name}: ${param.type}")
      }
      println("\nReturn type: ${collectFunction.returnType}")

      println("\n--- Executing collect function via reflection ---")

      // Execute the function by running a script that creates instances and calls the function
      val execScript = """
$scriptContent

val task = Task()
val state = AgentState(10)
val data1 = sequenceOf(1, 2, 3)
val data2 = sequenceOf(4, 5, 6)

println("Input state: " + state)
println("Input data1: " + data1.toList())
println("Input data2: " + data2.toList())

val result = task.collect(state, data1, data2)
println("Result: " + result)

result
"""

      val execResult = engine.eval(execScript)
      println("\nExecution completed successfully via reflection")
    } else {
      println("collect function not found")
    }
  } catch (e: Exception) {
    println("Error using reflection: ${e.message}")
    e.printStackTrace()
  }
}
