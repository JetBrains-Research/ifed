package org.jetbrains.ifed.engine.kotlin.common

import org.jetbrains.ifed.engine.api.common.SourceLocation
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.lang.reflect.Modifier
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.kotlinFunction

class ParsedPlan private constructor(private val classes: Map<String, Class<*>>) {
  companion object {
    private val log = LoggerFactory.getLogger(ParsedPlan::class.java)
    private const val PK_BYTE1 = 0x50.toByte()
    private const val PK_BYTE2 = 0x4B.toByte()

    // Each invocation loads classes through a fresh BytecodeClassLoader so any
    // mutable static state — top-level vars, companion-object var fields used
    // by builders/generators — starts from its declared initial value. Caching
    // would share the same Class instances (and their static state) across
    // every federate iteration in the worker process.
    operator fun invoke(plan: Path): ParsedPlan {
      val file = plan.toFile()
      val bytes = file.readBytes()
      if (bytes.size < 2 || bytes[0] != PK_BYTE1 || bytes[1] != PK_BYTE2) {
        throw IllegalArgumentException("Plan must be a JAR file (detected invalid format)")
      }
      val loader = BytecodeClassLoader(ParsedPlan::class.java.classLoader)
      return ParsedPlan(loader.loadClassesFromJar(bytes))
    }
  }

  @Serializable
  data class BuilderInfo(
    @SerialName("function_name") val functionName: String,
    @SerialName("base_dataset") val baseDataset: String? = null,
  )

  enum class BuilderKind { CONVERTER, GENERATOR }

  data class DiscoveredBuilder(
    val kind: BuilderKind,
    val baseDatasetName: String?,
    val baseSchema: Map<String, String>,
  )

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

  fun failureLocation(error: Throwable): SourceLocation? =
    generateSequence(error) { it.cause }.take(16).toList().asReversed().asSequence()
      .flatMap { it.stackTrace.asSequence() }.filter { it.className in classes }
      .mapNotNull { frame -> frame.fileName?.let { SourceLocation(it, frame.methodName, frame.lineNumber) } }
      .firstOrNull { it.valid() }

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
      val paramName = param.name ?: error("federate() parameter has no name")
      val recordClass = param.type.arguments.first().type?.classifier as? KClass<*>
        ?: error("Cannot resolve record class for dataset '$paramName'")
      val dsName = recordClass.simpleName?.removeSuffix("Record")
        ?: error("Record class has no name for dataset '$paramName'")
      dsName to extractSchema(recordClass)
    }
  }

  fun discoverBuilders(): Map<String, DiscoveredBuilder> {
    val federateFn = getFunction("federate")
    val datasetParams = federateFn.parameters.drop(1)
    if (datasetParams.isEmpty()) return emptyMap()

    val result = mutableMapOf<String, DiscoveredBuilder>()
    for (param in datasetParams) {
      val paramName = param.name ?: error("federate() parameter has no name")
      val recordClass = param.type.arguments.first().type?.classifier as? KClass<*>
        ?: error("Cannot resolve record class for dataset '$paramName'")
      val dsName = recordClass.simpleName?.removeSuffix("Record")
        ?: error("Record class has no name for dataset '$paramName'")

      // Look for make() companion function first, fall back to secondary constructors
      val makeFn = findMakeFunction(recordClass)
      if (makeFn != null) {
        val makeParams = makeFn.parameters.filter { it.kind == kotlin.reflect.KParameter.Kind.VALUE }
        when (makeParams.size) {
          0 -> result[dsName] = DiscoveredBuilder(BuilderKind.GENERATOR, null, emptyMap())
          1 -> {
            val baseClass = makeParams.first().type.classifier as? KClass<*>
              ?: error("Cannot resolve parameter type in ${recordClass.simpleName}.make()")
            val baseDsName = baseClass.simpleName?.removeSuffix("Record")
              ?: error("Base record class has no name")
            val baseSchema = extractSchema(baseClass)
            result[dsName] = DiscoveredBuilder(BuilderKind.CONVERTER, baseDsName, baseSchema)
          }
          else -> error(
            "${recordClass.simpleName}.make() must take 0 (generator) or 1 (converter) parameter, " +
              "found ${makeParams.size}"
          )
        }
        continue
      }

      // No make() found — physical dataset (no builder)
    }
    return result
  }

  private fun findMakeFunction(recordClass: KClass<*>): KFunction<*>? {
    val companionField = try {
      recordClass.java.getField("Companion")
    } catch (_: NoSuchFieldException) { return null }
    return companionField.type.declaredMethods
      .firstOrNull { it.name == "make" }
      ?.kotlinFunction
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

  private fun extractSchema(klass: KClass<*>): Map<String, String> {
    val ctor = klass.primaryConstructor
      ?: error("${klass.qualifiedName ?: klass.simpleName} has no primary constructor")
    return ctor.parameters.associate { p ->
      val fieldName = p.name ?: error("Record field has no name")
      val type = p.type.classifier as? KClass<*>
      val typeName = if (type?.java?.isEnum == true) "categorical" else type?.qualifiedName ?: p.type.toString()
      fieldName to typeName
    }
  }

  private suspend fun call(functionName: String, vararg args: Any?): Any? {
    val function = getFunction(functionName)
    tryPrint(functionName) {
      val argsHr = args.map { if (it is Sequence<*>) it.toList() else it }.joinToString(", ")
      "($argsHr)..."
    }

    val result = if (function.isSuspend) {
      function.callSuspend(*args)
    } else {
      function.call(*args)
    }

    tryPrint(functionName) { " => $result" }
    return result
  }

  private fun tryPrint(functionName: String, message: () -> String) {
    if (simulationMode) {
      val tid = Thread.currentThread().id % 10000
      log.debug("#$tid $functionName${message()}")
    }
  }
}
