package org.jetbrains.artifactStorage.io

/*class ArtifactAccessorTest {
  private val accessor = ArtifactAccessor()
  private lateinit var server: HttpServer
  private val storage = ConcurrentHashMap<String, ByteArray>()
  private var serverPort: Int = 0

  @TempDir
  lateinit var tmpDir: Path

  @BeforeEach
  fun setup() {
    storage.clear()
    server = HttpServer.create(InetSocketAddress(0), 0)
    serverPort = server.address.port

    server.createContext("/") { exchange ->
      val path = exchange.requestURI.path
      when (exchange.requestMethod) {
        "GET" -> {
          val data = storage[path]
          if (data != null) {
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
          } else {
            exchange.sendResponseHeaders(404, -1)
          }
        }

        "PUT" -> {
          val data = exchange.requestBody.readBytes()
          storage[path] = data
          exchange.sendResponseHeaders(200, -1)
        }

        else -> exchange.sendResponseHeaders(405, -1)
      }
      exchange.close()
    }
    server.start()
  }

  @AfterEach
  fun teardown() {
    server.stop(0)
  }

  @Test
  fun `download from file`() {
    val tmpFile = tmpDir.resolve("test.txt")
    tmpFile.toFile().writeText("test content")
    val access = ArtifactReadAccess(uri = tmpFile.toString(), type = ArtifactAccessType.FILE, checksum = "")
    val result = accessor.download(access).use { it.readBytes().decodeToString() }
    assertEquals("test content", result)
  }

  @Test
  fun `download from file with checksum verification`() {
    val tmpFile = tmpDir.resolve("test.txt")
    val content = "test content"
    tmpFile.toFile().writeText(content)
    val checksum = computeChecksum(content.toByteArray())
    val access = ArtifactReadAccess(uri = tmpFile.toString(), type = ArtifactAccessType.FILE, checksum = checksum)
    val result = accessor.download(access).use { it.readBytes().decodeToString() }
    assertEquals("test content", result)
  }

  @Test
  fun `download from file with wrong checksum throws exception`() {
    val tmpFile = tmpDir.resolve("test.txt")
    tmpFile.toFile().writeText("test content")
    val access = ArtifactReadAccess(uri = tmpFile.toString(), type = ArtifactAccessType.FILE, checksum = "wrong")
    assertThrows<ChecksumMismatchException> { accessor.download(access).use { it.readBytes() } }
  }

  @Test
  fun `download from non-existent file throws exception`() {
    val access = ArtifactReadAccess(uri = "/non/existent/path.txt", type = ArtifactAccessType.FILE, checksum = "")
    assertThrows<FileNotFoundException> { accessor.download(access) }
  }

  @Test
  fun `upload to file`() {
    val targetPath = tmpDir.resolve("subdir/output.txt")
    val access = ArtifactWriteAccess(type = ArtifactAccessType.FILE, uri = targetPath.toString())
    val content = "uploaded content"
    val data = ByteArrayInputStream(content.toByteArray())

    val checksum = accessor.upload(access, data)

    assertEquals("uploaded content", targetPath.toFile().readText())
    assertEquals(accessor.computeChecksum(content.toByteArray()), checksum)
  }

  @Test
  fun `upload to file overwrites existing`() {
    val tmpFile = tmpDir.resolve("existing.txt")
    tmpFile.toFile().writeText("old content")
    val access = ArtifactWriteAccess(type = ArtifactAccessType.FILE, uri = tmpFile.toString())
    val content = "new content"
    val data = ByteArrayInputStream(content.toByteArray())

    val checksum = accessor.upload(access, data)

    assertEquals("new content", tmpFile.toFile().readText())
    assertEquals(accessor.computeChecksum(content.toByteArray()), checksum)
  }

  @Test
  fun `download from url`() {
    storage["/test/file.txt"] = "url content".toByteArray()
    val access = ArtifactReadAccess(
      uri = "http://localhost:$serverPort/test/file.txt",
      type = ArtifactAccessType.URL,
      checksum = ""
    )

    val result = accessor.download(access).use { it.readBytes().decodeToString() }
    assertEquals("url content", result)
  }

  @Test
  fun `download from url with checksum verification`() {
    val content = "url content"
    storage["/test/file.txt"] = content.toByteArray()
    val checksum = computeChecksum(content.toByteArray())
    val access = ArtifactReadAccess(
      uri = "http://localhost:$serverPort/test/file.txt",
      type = ArtifactAccessType.URL,
      checksum = checksum
    )

    val result = accessor.download(access).use { it.readBytes().decodeToString() }
    assertEquals("url content", result)
  }

  @Test
  fun `upload to url`() {
    val access =
      ArtifactWriteAccess(type = ArtifactAccessType.URL, uri = "http://localhost:$serverPort/upload/data.bin")
    val content = "uploaded via url"
    val data = ByteArrayInputStream(content.toByteArray())
    val checksum = accessor.upload(access, data)
    assertEquals("uploaded via url", storage["/upload/data.bin"]?.decodeToString())
    assertEquals(accessor.computeChecksum(content.toByteArray()), checksum)
  }

  @Test
  fun `upload to url with error response throws exception`() {
    // Create a server context that always returns 500
    server.createContext("/error") { exchange ->
      exchange.sendResponseHeaders(500, -1)
      exchange.close()
    }

    val access = ArtifactWriteAccess(type = ArtifactAccessType.URL, uri = "http://localhost:$serverPort/error/file.txt")
    val data = ByteArrayInputStream("data".toByteArray())
    assertThrows<RuntimeException> { accessor.upload(access, data) }
  }

  private fun computeChecksum(data: ByteArray): String = accessor.computeChecksum(data)
}
*/
