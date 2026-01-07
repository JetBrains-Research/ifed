package org.jetbrains.ifed.common.serialize

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.serializer

/**
 * Serializes any @Serializable object to a ByteString using Protocol Buffers format.
 *
 * @receiver Any @Serializable object to serialize
 * @return ByteString containing the serialized data
 */
@OptIn(ExperimentalSerializationApi::class)
inline fun <reified T> T.toProto(): ByteString =
  ByteString(ProtoBuf.encodeToByteArray(serializer(), this))

/**
 * Deserializes a ByteString to an object using the companion object as a type witness.
 * Usage: MyClass.deserialize(bytes)
 *
 * The companion object must be defined (even if empty) for this to work.
 * The type is inferred from the KClass of the companion's outer class.
 *
 * @receiver Companion object of a @Serializable data class
 * @param bytes ByteString containing serialized data
 * @return Deserialized object of the companion's outer class type
 */
@OptIn(ExperimentalSerializationApi::class)
inline fun <reified T : Any> fromProto(bytes: ByteString): T =
  ProtoBuf.decodeFromByteArray(serializer(), bytes.toByteArray())
