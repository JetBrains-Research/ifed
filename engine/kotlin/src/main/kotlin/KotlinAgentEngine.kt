package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager


class KotlinAgentEngine : AgentEngine {
  val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun federate(ctx: FederateContext) {
    val code = ctx.plan.decodeToString()
      .lines()
      .filterNot { it.startsWith("#!") }
      .joinToString("\n")

    engine.eval(code)
    val federateFn = engine.eval("::federate") as kotlin.reflect.KFunction<*>
    val stateArg = federateFn.parameters.first()
    val stateType = stateArg.type.classifier as kotlin.reflect.KClass<*>
    val serializer = createSerializer(stateType)
    val state = ProtoBuf.decodeFromByteArray(serializer, ctx.input.toFile().readBytes())
    val data1 = sequenceOf(1, 2, 3)
    val data2 = sequenceOf(4, 5, 6)
    val result = federateFn.call(state, data1, data2)
    @Suppress("UNCHECKED_CAST")
    ctx.output.toFile().writeBytes(ProtoBuf.encodeToByteArray(serializer as KSerializer<Any?>, result))
  }
}
