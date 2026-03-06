import org.jetbrains.ifed.dataset.api.Dataset

@Dataset(name = "test-records")
data class TestRecord(
  val count: Int,
  val label: String,
)

@Dataset(name = "retention-records", maxSizeBytes = 1024, maxAgeHours = 2)
data class RetentionRecord(
  val value: Double,
)

data class NotAnnotated(val x: Int)

class TypedDatasetWriterTest {
  /*
  @TempDir
  lateinit var tempDir: Path

  @AfterEach
  fun cleanup() {
    clearAllMocks()
  }

  @Test
  fun `dataset returns typed writer with correct version`() {
    val writer = TypedDatasetWriterImpl<TestRecord>()

    val expectedVersion = "adf"
    assertEquals(expectedVersion, writer.version)
  }

  @Test
  fun `dataset writes records that can be read back`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val runtime = createRuntime(storage)

    val writer = runtime.dataset<TestRecord>()
    writer.write(TestRecord(count = 1, label = "first"))
    writer.write(TestRecord(count = 2, label = "second"))

    val reader = storage.openToRead("test-records", writer.version)
    val records = reader.iterate().toList()

    assertEquals(2, records.size)
    assertEquals(1, records[0].fields["count"])
    assertEquals("first", records[0].fields["label"])
    assertEquals(2, records[1].fields["count"])
    assertEquals("second", records[1].fields["label"])
  }

  @Test
  fun `dataset called twice returns writer with same version`() {
    val runtime = createRuntime()

    val writer1 = runtime.dataset<TestRecord>()
    val writer2 = runtime.dataset<TestRecord>()

    assertEquals(writer1.version, writer2.version)
  }

  @Test
  fun `dataset throws for class without @Dataset annotation`() {
    val runtime = createRuntime()

    assertFailsWith<IllegalStateException> {
      runtime.dataset(NotAnnotated::class)
    }
  }

  @Test
  fun `dataset resolves retention from annotation`() {
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val mockWriter = mockk<DatasetWriter>(relaxed = true)
    val retentionSlot = slot<RetentionPolicy>()
    every { datasets.openToWrite(any(), capture(retentionSlot)) } returns mockWriter

    val runtime = createRuntime(datasets)
    runtime.dataset<RetentionRecord>()

    assertEquals(1024L, retentionSlot.captured.maxSizeBytes)
    assertEquals(Duration.ofHours(2), retentionSlot.captured.maxAge)
  }

  @Test
  fun `dataset uses default retention when annotation has sentinel values`() {
    val datasets = mockk<DatasetStorage>(relaxed = true)
    val mockWriter = mockk<DatasetWriter>(relaxed = true)
    val retentionSlot = slot<RetentionPolicy>()
    every { datasets.openToWrite(any(), capture(retentionSlot)) } returns mockWriter

    val defaultRetention = RetentionPolicy(maxSizeBytes = 999, maxAge = Duration.ofHours(10))
    val runtime = createRuntime(datasets, datasetRetention = defaultRetention)

    // TestRecord has maxSizeBytes=-1, maxAgeHours=-1, so defaults should apply
    runtime.dataset<TestRecord>()

    assertEquals(999L, retentionSlot.captured.maxSizeBytes)
    assertEquals(Duration.ofHours(10), retentionSlot.captured.maxAge)
  }

  private fun createRuntime(
    storage: DatasetStorage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir)),
    datasetRetention: RetentionPolicy = RetentionPolicy(),
  ): AgentRuntime {
    val ctx = AgentRuntimeContext(
      population = "test-pop",
      version = Version(major = 1, minor = 0, patch = 0),
      retryDelay = Duration.ofMillis(100),
      datasetRetention = datasetRetention,
    )
    return AgentRuntime(
      ctx = ctx,
      assigner = mockk<AssignerClient>(relaxed = true),
      executor = mockk(relaxed = true),
      history = mockk(relaxed = true),
      datasets = storage,
      supervisor = SystemLoadDetectorNoOp(),
    )
  }*/
}
