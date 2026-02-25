package org.jetbrains.ifed.engine.sandbox.common

import io.netty.channel.Channel
import io.netty.channel.EventLoopGroup
import io.netty.channel.ServerChannel
import io.netty.channel.epoll.EpollDomainSocketChannel
import io.netty.channel.epoll.EpollEventLoopGroup
import io.netty.channel.epoll.EpollServerDomainSocketChannel
import io.netty.channel.kqueue.KQueueDomainSocketChannel
import io.netty.channel.kqueue.KQueueEventLoopGroup
import io.netty.channel.kqueue.KQueueServerDomainSocketChannel
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class WorkerTransport : AutoCloseable {
  val eventLoopGroup: EventLoopGroup
  val serverChannelType: Class<out ServerChannel>
  val clientChannelType: Class<out Channel>

  init {
    when (OsPlatform.current) {
      OsPlatform.MAC_OS -> {
        eventLoopGroup = KQueueEventLoopGroup()
        serverChannelType = KQueueServerDomainSocketChannel::class.java
        clientChannelType = KQueueDomainSocketChannel::class.java
      }

      OsPlatform.LINUX -> {
        eventLoopGroup = EpollEventLoopGroup()
        serverChannelType = EpollServerDomainSocketChannel::class.java
        clientChannelType = EpollDomainSocketChannel::class.java
      }

      else -> throw IllegalStateException("Unsupported OS: ${OsPlatform.current}")
    }
  }

  override fun close() {
    try {
      eventLoopGroup.shutdownGracefully(100, 2000, TimeUnit.MILLISECONDS).sync()
    } catch (e: Exception) {
      log.warn("Error shutting down event loop group: ${e.message}")
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(WorkerTransport::class.java)
  }
}
