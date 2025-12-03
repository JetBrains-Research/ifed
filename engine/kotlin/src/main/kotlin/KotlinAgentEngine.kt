package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.decodeToString
import org.jetbrains.ifed.engine.api.AgentEngine
import org.jetbrains.ifed.engine.api.FederateContext
import javax.script.ScriptEngineManager

class KotlinAgentEngine : AgentEngine {
  val engine = ScriptEngineManager().getEngineByExtension("kts")
    ?: throw IllegalStateException("Kotlin script engine not found")

  override suspend fun federate(ctx: FederateContext) {
    val code = ctx.plan.decodeToString()
      .lines()
      .filterNot { it.startsWith("#!") }
      .joinToString("\n")

    engine.eval(code)
    val federateFn = engine.eval("::federate") as kotlin.reflect.KFunction<*>
    val state = engine.eval("AgentState(10)") // todo: resolve
    val data1 = sequenceOf(1, 2, 3)
    val data2 = sequenceOf(4, 5, 6)
    val result = federateFn.call(state, data1, data2)
    println("Result: $result")

    /*federateFn.valueParameters.forEach { param ->
      println("  - ${param.name}: ${param.type}")
    }*/
  }
}
