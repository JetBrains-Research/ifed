package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import java.lang.reflect.Modifier
import kotlin.reflect.KFunction
import kotlin.reflect.full.callSuspend
import kotlin.reflect.jvm.kotlinFunction

class ParsedPlan(plan: ByteString) {
  companion object {
    // ANSI color codes
    private const val YELLOW = "\u001B[33m"
    private const val RESET = "\u001B[0m"

    // JAR file magic bytes
    private const val PK_BYTE1 = 0x50.toByte()
    private const val PK_BYTE2 = 0x4B.toByte()
  }

  private val classLoader = BytecodeClassLoader(this::class.java.classLoader)
  private val classes: Map<String, Class<*>>
  private val simulationMode = System.getProperty("SIMULATION_MODE")?.toBoolean() ?: false

  init {
    val bytes = plan.toByteArray()
    if (bytes.size < 2 || bytes[0] != PK_BYTE1 || bytes[1] != PK_BYTE2) {
      throw IllegalArgumentException("Plan must be a JAR file (detected invalid format)")
    }

    classes = classLoader.loadClassesFromJar(bytes)
  }

  fun getFunction(name: String): KFunction<*> {
    for ((_, clazz) in classes) {
      val javaMethod = try {
        clazz.declaredMethods.find { method -> method.name == name && Modifier.isStatic(method.modifiers) }
      } catch (_: SecurityException) {
        null
      }

      javaMethod?.kotlinFunction?.let { return it }
    }

    val allFreeFunctions = classes.flatMap { (className, clazz) ->
      try {
        clazz.declaredMethods
          .filter { Modifier.isStatic(it.modifiers) }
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

  suspend fun init(): Any? = call("init")

  suspend fun prepare(serverState: Any): Pair<Any, Any> {
    @Suppress("UNCHECKED_CAST")
    return call("prepare", serverState) as? Pair<Any, Any>
      ?: throw IllegalStateException("prepare() must return a Pair")
  }

  suspend fun aggregate(agentStates: Sequence<Any>): Any? = call("aggregate", agentStates)

  suspend fun finalize(aggregatedState: Any, interState: Any): Any? =
    call("finalize", aggregatedState, interState)

  suspend fun federate(state: Any, vararg datasets: Any?): Any? =
    call("federate", state, *datasets)

  suspend fun test(): Any? = call("test")

  fun getDatasetNames() = getFunction("federate").parameters
    .drop(1) // Skip the state parameter
    .map { it.name ?: "data" }

  @OptIn(ExperimentalSerializationApi::class)
  fun serverState(bytes: ByteArray): String {
    return try {
      val stateType = getFunction("init").returnType
      val serializer = createSerializer<Any>(stateType)
      val state = ProtoBuf.decodeFromByteArray(serializer, bytes)
      state.toString()
    } catch (_: Exception) {
      bytes.joinToString("") { "%02x".format(it) }
    }
  }

  private suspend fun call(functionName: String, vararg args: Any?): Any? {
    val function = getFunction(functionName)
    val tid = Thread.currentThread().id % 10000
    tryPrint(functionName, tid) {
      val argsHr = args.map { if (it is Sequence<*>) it.toList() else it }.joinToString(", ")
      "($argsHr)..."
    }

    val result = if (function.isSuspend) {
      function.callSuspend(*args)
    } else {
      function.call(*args)
    }

    tryPrint(functionName, tid) { " => $result" }
    return result
  }

  private fun tryPrint(functionName: String, threadId: Long, message: () -> String) {
    if (simulationMode) {
      println("#$threadId $functionName${message()}")
    }
  }
}
