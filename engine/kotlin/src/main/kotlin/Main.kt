package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.engine.api.FederateContext
import java.nio.file.Path

fun bs(s: String) = ByteString(s.toByteArray())

suspend fun main() {
  val task = ByteString(
    object {}.javaClass.getResourceAsStream("/task.kts")
      ?.bufferedReader()
      ?.readText()
      ?.toByteArray()
      ?: throw IllegalStateException("Could not find task.kts in resources")
  )

  val engine = KotlinAgentEngine()
  engine.federate(
    FederateContext(
      plan = task,
      input = Path.of("/tmp/kotlin.in"),
      output = Path.of("/tmp/kotlin.out"),
      datasets = mapOf(
        "data1" to sequenceOf(bs("1"), bs("2"), bs("3")),
        "data2" to sequenceOf(bs("4"), bs("5"), bs("6"))
      )
    )
  )

  // Use JSR223 Kotlin script engine
  /*val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  // Compile and evaluate the script in current context
  println("Compiling script...\n")
  engine.eval(scriptContent)

  try {
    // Get the federate function reference from the engine context using reflection
    val federateRef = engine.eval("::federate") as kotlin.reflect.KFunction<*>

    println("Found federate function using reflection")

    println("\nFunction: ${federateRef.name}")
    println("\nParameters:")
    federateRef.valueParameters.forEach { param ->
      println("  - ${param.name}: ${param.type}")
    }
    println("\nReturn type: ${federateRef.returnType}")

    println("\n--- Executing federate function via reflection ---")

    // Create instances in the same context and retrieve them
    val state = engine.eval("AgentState(10)")
    val data1 = sequenceOf(1, 2, 3)
    val data2 = sequenceOf(4, 5, 6)

    println("Input state: $state")
    println("Input data1: ${(data1 as Sequence<*>).toList()}")
    println("Input data2: ${(data2 as Sequence<*>).toList()}")

    // Invoke the function using reflection
    val result = federateRef.call(state, data1, data2)

    println("Result: $result")
    println("\nExecution completed successfully via reflection")
  } catch (e: Exception) {
    println("Error using reflection: ${e.message}")
    e.printStackTrace()
  }*/
}
