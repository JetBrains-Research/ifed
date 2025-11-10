package org.jetbrains.ifed.common.server

import com.google.protobuf.MessageLite
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import io.ktor.utils.io.charsets.*
import kotlinx.io.readByteArray
import kotlin.reflect.jvm.javaType

class ProtobufConverter : ContentConverter {
    override suspend fun deserialize(
        charset: Charset,
        typeInfo: TypeInfo,
        content: ByteReadChannel
    ): Any? {
        val bytes = content.readRemaining().readByteArray()
        val klass = try {
            Class.forName(typeInfo.kotlinType?.javaType?.typeName ?: return null)
        } catch (_: ClassNotFoundException) {
            return null
        }

        if (!MessageLite::class.java.isAssignableFrom(klass)) {
            return null
        }

        val parseMethod = klass.getMethod("parseFrom", ByteArray::class.java)
        return parseMethod.invoke(null, bytes)
    }

    override suspend fun serialize(
        contentType: ContentType,
        charset: Charset,
        typeInfo: TypeInfo,
        value: Any?
    ): OutgoingContent {
        return ByteArrayContent(
            (value as MessageLite).toByteArray(),
            ContentType.Application.ProtoBuf
        )
    }
}