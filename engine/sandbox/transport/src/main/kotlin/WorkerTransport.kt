package org.jetbrains.ifed.engine.sandbox.transport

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
    val osName = System.getProperty("os.name").lowercase()
    if (osName.contains("mac") || osName.contains("darwin")) {
      eventLoopGroup = KQueueEventLoopGroup()
      serverChannelType = KQueueServerDomainSocketChannel::class.java
      clientChannelType = KQueueDomainSocketChannel::class.java
    } else if (osName.contains("linux")) {
      eventLoopGroup = EpollEventLoopGroup()
      serverChannelType = EpollServerDomainSocketChannel::class.java
      clientChannelType = EpollDomainSocketChannel::class.java
    } else {
      throw UnsupportedOperationException("Unix domain sockets are not supported on this platform: $osName")
    }
  }

  override fun close() {
    try {
      eventLoopGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync()
    } catch (e: Exception) {
      log.warn("Error shutting down event loop group: ${e.message}")
    }
  }

  companion object {
    private val log = LoggerFactory.getLogger(WorkerTransport::class.java)
  }
}
