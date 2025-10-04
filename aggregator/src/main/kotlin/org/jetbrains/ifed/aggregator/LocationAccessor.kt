package org.jetbrains.ifed.aggregator

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consumeEach
import org.jetbrains.aggregator.api.Location
import org.jetbrains.aggregator.api.LocationGroup
import org.jetbrains.aggregator.api.LocationRoot

data class LocationGroupItem(val target: String, val content: String)

private interface LocationIO {
    suspend fun read(target: String): String
    suspend fun write(target: String, content: String)
}

private class InplaceLocationIO : LocationIO {
    override suspend fun read(target: String): String {
        return target
    }

    override suspend fun write(target: String, content: String) {
        // noop: content is already in target
    }
}

class LocationAccessor {
    suspend fun read(location: Location) = selectIO(location.root).read(location.target)
    suspend fun write(location: Location, content: String) = selectIO(location.root).write(location.target, content)

    suspend fun read(group: LocationGroup): ReceiveChannel<LocationGroupItem> {
        val ch = Channel<LocationGroupItem>(Channel.BUFFERED)
        val io = selectIO(group.root)
        group.targetList.forEach { target ->
            val content = io.read(target)
            ch.send(LocationGroupItem(target, content))
        }

        ch.close()
        return ch
    }

    suspend fun write(group: LocationGroup, content: ReceiveChannel<LocationGroupItem>) {
        val io = selectIO(group.root)
        content.consumeEach { item ->
            io.write(item.target, item.content)
        }
    }


    private fun selectIO(root: LocationRoot) = when (root.rootTypeCase) {
        LocationRoot.RootTypeCase.INPLACE -> InplaceLocationIO()
        else -> throw IllegalArgumentException("Unknown location root type: ${root.rootTypeCase}")
    }
}