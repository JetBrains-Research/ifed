package org.jetbrains.ifed.objectStorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.objectStorage.api.ObjectReference
import org.jetbrains.objectStorage.api.objectReference
import java.nio.file.Path
import kotlin.io.path.div

class FileStorage(private val rootPath: Path) : ObjectStorage {
    override suspend fun read(ref: ObjectReference): ByteString = withContext(Dispatchers.IO) {
        val targetFile = (rootPath / ref.path).toFile()
        ByteString(targetFile.readBytes())
    }

    override suspend fun write(path: String, content: ByteString) = withContext(Dispatchers.IO) {
        val targetFile = (rootPath / path).toFile()
        targetFile.parentFile.mkdirs()
        targetFile.writeBytes(content.toByteArray())
        objectReference {
            this.path = path
            checksum = content.checksum()
        }
    }
}