package org.jetbrains.ifed.engine.kotlin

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

  // Compile and evaluate the script in current context
  println("Compiling script...\n")
  engine.eval(scriptContent)

  try {
    // Get the Task class from the engine context using reflection
    val taskClass = engine.eval("Task::class") as kotlin.reflect.KClass<*>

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

      // Create instances in the same context and retrieve them
      val task = engine.eval("Task()")
      val state = engine.eval("AgentState(10)")
      val data1 = sequenceOf(1, 2, 3)
      val data2 = sequenceOf(4, 5, 6)

      println("Input state: $state")
      println("Input data1: ${(data1 as Sequence<*>).toList()}")
      println("Input data2: ${(data2 as Sequence<*>).toList()}")

      // Invoke the function using reflection
      val result = collectFunction.call(task, state, data1, data2)

      println("Result: $result")
      println("\nExecution completed successfully via reflection")
    } else {
      println("collect function not found")
    }
  } catch (e: Exception) {
    println("Error using reflection: ${e.message}")
    e.printStackTrace()
  }
}
