package org.jetbrains.ifed.common.std

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
fun <A, B> ReceiveChannel<A>.map(transform: suspend (A) -> B): ReceiveChannel<B> =
    GlobalScope.produce {
        for (msg in this@map) {
            send(transform(msg))
        }
    }