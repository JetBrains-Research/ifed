package org.jetbrains.ifed.engine.kotlin.common

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.lang.reflect.Modifier
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.reflect.KFunction
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.kotlinFunction

class ParsedPlan private constructor(
  private val classLoader: BytecodeClassLoader,
  private val classes: Map<String, Class<*>>,
) {
  companion object {
    private const val PK_BYTE1 = 0x50.toByte()
    private const val PK_BYTE2 = 0x4B.toByte()

    private data class CacheKey(val path: String, val size: Long, val lastModified: Long)

    private val cache = ConcurrentHashMap<CacheKey, ParsedPlan>()

    operator fun invoke(plan: Path): ParsedPlan {
      val file = plan.toFile()
      val key = CacheKey(file.canonicalPath, file.length(), file.lastModified())
      return cache.computeIfAbsent(key) {
        val bytes = file.readBytes()
        if (bytes.size < 2 || bytes[0] != PK_BYTE1 || bytes[1] != PK_BYTE2) {
          throw IllegalArgumentException("Plan must be a JAR file (detected invalid format)")
        }
        val loader = BytecodeClassLoader(ParsedPlan::class.java.classLoader)
        ParsedPlan(loader, loader.loadClassesFromJar(bytes))
      }
    }
  }

  @Serializable
  data class BuilderInfo(val function_name: String, val base_dataset: String? = null) {
    val functionName get() = function_name
    val baseDataset get() = base_dataset
  }

  private val simulationMode = System.getProperty("SIMULATION_MODE")?.toBoolean() ?: false
  private val functionCache = ConcurrentHashMap<String, KFunction<*>>()
  private val json = Json { ignoreUnknownKeys = true }

  fun getFunction(name: String): KFunction<*> = functionCache.getOrPut(name) {
    for ((_, clazz) in classes) {
      val javaMethod = try {
        clazz.declaredMethods.find { method -> method.name == name && Modifier.isStatic(method.modifiers) }
      } catch (_: SecurityException) {
        null
      }

      javaMethod?.kotlinFunction?.let { return@getOrPut it }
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

  fun getDatasetFields(): Map<String, Map<String, String>> {
    val federateFn = getFunction("federate")
    return federateFn.parameters.drop(1).associate { param ->
      val name = param.name ?: error("federate() parameter has no name")
      val recordType = param.type.arguments.first().type
      val recordClass = recordType?.classifier as? kotlin.reflect.KClass<*>
        ?: error("Cannot resolve record class for dataset '$name'")
      val ctor = recordClass.primaryConstructor
        ?: error("Record class ${recordClass.qualifiedName} has no primary constructor")
      val fields = ctor.parameters.associate { p ->
        val fieldName = p.name ?: error("Record field has no name")
        val typeName = (p.type.classifier as? kotlin.reflect.KClass<*>)?.qualifiedName ?: p.type.toString()
        fieldName to typeName
      }
      name to fields
    }
  }

  fun getBuilders(planPath: Path): Map<String, BuilderInfo> {
    val file = planPath.toFile()
    if (!file.exists()) return emptyMap()
    return try {
      ZipFile(file).use { zip ->
        val entry = zip.getEntry("builders.json") ?: return emptyMap()
        val text = zip.getInputStream(entry).bufferedReader().readText()
        json.decodeFromString<Map<String, BuilderInfo>>(text)
      }
    } catch (_: Exception) {
      emptyMap()
    }
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun serverState(bytes: ByteArray): String {
    return try {
      val stateType = getFunction("init").returnType
      val serializer = createSerializer<Any>(stateType)
      val state = proto.decodeFromByteArray(serializer, bytes)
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
