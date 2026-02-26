package org.jetbrains.ifed.engine.kotlin.common

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import kotlin.reflect.typeOf

class SerializerTest {
  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize primitive types`() {
    data class PrimitiveData(
      val intVal: Int,
      val longVal: Long,
      val doubleVal: Double,
      val floatVal: Float,
      val boolVal: Boolean,
      val stringVal: String
    )

    val serializer = createSerializer<PrimitiveData>(typeOf<PrimitiveData>())
    val original = PrimitiveData(42, 123L, 3.14, 2.5f, true, "test")
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize nested data classes`() {
    data class Inner(val value: String, val count: Int)
    data class Outer(val inner: Inner, val id: Long)

    val serializer = createSerializer<Outer>(typeOf<Outer>())
    val original = Outer(Inner("nested", 5), 999L)
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize list of primitives`() {
    data class ListData(val numbers: List<Double>, val names: List<String>)

    val serializer = createSerializer<ListData>(typeOf<ListData>())
    val original = ListData(listOf(1.0, 2.0, 3.0), listOf("a", "b", "c"))
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize nullable fields - all present`() {
    data class NullableData(val required: String, val optional: String?)

    val serializer = createSerializer<NullableData>(typeOf<NullableData>())
    val original = NullableData("required", "optional")
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize nullable fields - null value`() {
    data class NullableData(val required: String, val optional: String?)

    val serializer = createSerializer<NullableData>(typeOf<NullableData>())
    val original = NullableData("required", null)
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `optional field with default value`() {
    data class OptionalData(val required: String, val optional: Int = 100)

    val serializer = createSerializer<OptionalData>(typeOf<OptionalData>())
    val original = OptionalData("test", 42)
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize empty lists`() {
    data class EmptyLists(val numbers: List<Int>, val strings: List<String>)

    val serializer = createSerializer<EmptyLists>(typeOf<EmptyLists>())
    val original = EmptyLists(emptyList(), emptyList())
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize map types`() {
    data class MapData(val metadata: Map<String, String>, val counts: Map<String, Int>)

    val serializer = createSerializer<MapData>(typeOf<MapData>())
    val original = MapData(
      mapOf("key1" to "value1", "key2" to "value2"),
      mapOf("count1" to 10, "count2" to 20)
    )
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize deeply nested structures`() {
    data class Level3(val value: String)
    data class Level2(val level3: Level3, val count: Int)
    data class Level1(val level2: Level2, val id: Long)

    val serializer = createSerializer<Level1>(typeOf<Level1>())
    val original = Level1(Level2(Level3("deep"), 5), 999L)
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `serialize and deserialize multiple nullable fields`() {
    data class MultiNullable(
      val required: String,
      val opt1: String?,
      val opt2: Int?,
      val opt3: List<String>?
    )

    val serializer = createSerializer<MultiNullable>(typeOf<MultiNullable>())
    val original = MultiNullable("required", "present", null, listOf("a", "b"))
    val bytes = ProtoBuf.encodeToByteArray(serializer, original)
    val decoded = ProtoBuf.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original, decoded)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `round-trip preserves proto3 default values`() {
    data class AgentState(val weights: List<Double>, val count: Int, val label: String, val active: Boolean)

    val serializer = createSerializer<AgentState>(typeOf<AgentState>())
    val original = AgentState(emptyList(), 0, "", false)

    val bytes = proto.encodeToByteArray(serializer, original)
    val decoded = proto.decodeFromByteArray(serializer, bytes)

    Assertions.assertEquals(original.weights, decoded.weights)
    Assertions.assertEquals(original.count, decoded.count)
    Assertions.assertEquals(original.label, decoded.label)
    Assertions.assertEquals(original.active, decoded.active)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `round-trip with non-default values then default values`() {
    data class State(val round: Int, val values: List<Double>)

    val serializer = createSerializer<State>(typeOf<State>())

    // First encode with non-default values
    val nonDefault = State(5, listOf(1.0, 2.0))
    val bytes1 = proto.encodeToByteArray(serializer, nonDefault)
    val decoded1 = proto.decodeFromByteArray(serializer, bytes1)
    Assertions.assertEquals(nonDefault, decoded1)

    // Then encode the same type with default/empty values
    val withDefaults = State(0, emptyList())
    val bytes2 = proto.encodeToByteArray(serializer, withDefaults)
    val decoded2 = proto.decodeFromByteArray(serializer, bytes2)
    Assertions.assertEquals(withDefaults, decoded2)
  }
}
