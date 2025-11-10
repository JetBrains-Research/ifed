import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionMetadata
import io.temporal.client.WorkflowOptions
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.assigner.api.*
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec.TaskInfo.TaskAssignmentMode.TASK_ASSIGNMENT_MODE_MULTIPLE
import org.jetbrains.ifed.assigner.core.FederatedProtocol
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.driver.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.stream.Stream
import kotlin.test.assertFailsWith

class FederatedProtocolTest {

    private val workflowClient: WorkflowClient = mockk()

    @Test
    fun testRequestEligibleTasksReturnsEmptyResponseWhenNoIterationsFound() = runTest {
        every { workflowClient.listExecutions(any()) } returns Stream.empty()
        val protocol = FederatedProtocol(FederatedProtocolContext(""), workflowClient)
        val response = protocol.requestEligibleTasks(eligibilityEvalTaskRequest {})

        assertNotNull(response)
        assertFalse(response.hasEligibilityEvalTask())
        assertEquals("", response.sessionId)
    }

    fun mockEnv(iteration: FederatedIteration, sessionId: String = "s", iterationId: String = "i") {
        WorkflowClient::class.apply {
            mockkStatic(this)
            every { WorkflowClient.start(any()) } returns WorkflowExecution.newBuilder()
                .setWorkflowId(sessionId)
                .build()
        }

        workflowClient.apply {
            every { listExecutions(any()) } returns Stream.of(
                mockk<WorkflowExecutionMetadata>().apply {
                    every { execution } returns WorkflowExecution.newBuilder()
                        .setWorkflowId(iterationId)
                        .build()
                }
            )
            every {
                newWorkflowStub(
                    FederatedIterationWorkflow::class.java,
                    iterationId
                )
            } returns mockk<FederatedIterationWorkflow>().apply {
                every { describe() } returns iteration
            }
            every {
                newWorkflowStub(AgentSessionWorkflow::class.java, any<WorkflowOptions>())
            } returns mockk<AgentSessionWorkflow>().apply {
                every { execute(any()) } returns AgentSessionResult()
            }
        }
    }

    @Test
    fun testEligibilityRequestPassesParametersCorrectly() = runTest {
        mockEnv(
            FederatedIteration(
                taskId = "task-1",
                iterationNumber = 3,
                population = Population(
                    name = "/test/population",
                    version = VersionRange(Version.parse("1.0.0"), Version.parse("2.0.0"))
                ),
                computation = Computation(
                    policy = ComputationPolicy(
                        dataAvailability = DataAvailability(
                            datasetUri = "/some/dataset",
                            minCount = 100
                        ),
                        agentSeparation = AgentSeparation(
                            iterationDelta = 1000
                        )
                    )
                )
            ),
            "session-id-123",
            "test-iteration-id",
        )

        val context = FederatedProtocolContext(
            gatewayEndpoint = "http://test-gateway:8080",
            startToAssignTimeout = Duration.ofMinutes(1),
            assignToSubmitTimeout = Duration.ofMinutes(10),
            eligibilityAcceptDelayMin = Duration.ofSeconds(5),
            eligibilityAcceptDelayMax = Duration.ofSeconds(15),
            eligibilityRejectDelayMin = Duration.ofSeconds(30),
            eligibilityRejectDelayMax = Duration.ofSeconds(60)
        )

        val protocol = FederatedProtocol(context, workflowClient)
        val response = protocol.requestEligibleTasks(eligibilityEvalTaskRequest {
            populationName = "/test/population"
            clientVersion = clientVersion {
                versionCode = "1.5.0"
            }
        })

        response.apply {
            assertEquals("http://test-gateway:8080", taskAssignmentForwardingInfo.targetUriPrefix)
            assertEquals("session-id-123", sessionId)
            assertEquals(5, retryWindowIfAccepted.delayMin.seconds)
            assertEquals(15, retryWindowIfAccepted.delayMax.seconds)
            assertEquals(30, retryWindowIfRejected.delayMin.seconds)
            assertEquals(60, retryWindowIfRejected.delayMax.seconds)
            eligibilityEvalTask.apply {
                PopulationEligibilitySpec.parseFrom(populationEligibilitySpec.inlineResource.data).apply {
                    assertTrue(isInitialized)
                    assertEquals(2, eligibilityPoliciesCount)
                    eligibilityPoliciesList.apply {
                        assertEquals("MinimumSeparationPolicy-0", get(0).name)
                        assertEquals("DataAvailabilityPolicy-0", get(1).name)
                        get(0).minSepPolicy.apply {
                            assertEquals(1000, minimumSeparation)
                            assertEquals(3, currentIndex)
                        }
                        get(1).dataAvailabilityPolicy.apply {
                            assertEquals(100, minExampleCount)
                            assertEquals("/some/dataset", selector.collectionUri)
                        }
                    }
                    assertEquals(1, taskInfoCount)
                    taskInfoList.first().apply {
                        assertEquals("task-1", taskName)
                        assertEquals(TASK_ASSIGNMENT_MODE_MULTIPLE, taskAssignmentMode)
                        assertEquals(listOf(0, 1), eligibilityPolicyIndicesList)
                    }
                }
            }

        }

        val query = """
            WorkflowType = 'FederatedIterationWorkflow' AND
            Population IN ('/test', '/test/population') AND 
            Assignable = true AND 
            ExecutionStatus = 'Running'
        """.trimIndent()
        verify(exactly = 1) { workflowClient.listExecutions(query) }
    }

    @Test
    fun testRequestEligibleTasksFiltersOutIterationsWithVersionMismatch() = runTest {
        mockEnv(
            FederatedIteration(
                population = Population(
                    version = VersionRange.of("3.0.0", "3.5.0")
                )
            )
        )

        val protocol = FederatedProtocol(FederatedProtocolContext(), workflowClient)
        val response = protocol.requestEligibleTasks(eligibilityEvalTaskRequest {
            populationName = "/test/population"
            clientVersion = clientVersion {
                versionCode = "3.5.1"
            }
        })

        assertFalse(response.hasEligibilityEvalTask())
    }

    @Test
    fun testRequestEligibleTasksFiltersInIterationsWithVersionMatch() = runTest {
        mockEnv(
            FederatedIteration(
                population = Population(
                    version = VersionRange.of("3.0.0", "3.5.0")
                )
            )
        )

        val protocol = FederatedProtocol(FederatedProtocolContext(), workflowClient)
        val response = protocol.requestEligibleTasks(eligibilityEvalTaskRequest {
            populationName = "/test/population"
            clientVersion = clientVersion {
                versionCode = "3.4.2"
            }
        })

        assertTrue(response.hasEligibilityEvalTask())
    }

    @Test
    fun testAssignTasksPassesParametersCorrectly() = runTest {
        val sessionWorkflow = mockk<AgentSessionWorkflow>().apply {
            every { assign(any()) } returns Unit
            every { getTasks(any()) } returns AgentTasks(
                tasks = listOf(
                    AgentTask(
                        taskId = "t1",
                        iterationId = "it1",
                        computation = Computation(
                            plan = ArtifactReference(inplaceContent = "plan"),
                            sourceCheckpoint = ArtifactReference(inplaceContent = "cp1"),
                        ),
                        storage = ArtifactStorageType.InPlace,
                    ),
                    AgentTask(
                        taskId = "t2",
                        iterationId = "it2",
                        computation = Computation(
                            plan = ArtifactReference(path = "plan"),
                            sourceCheckpoint = ArtifactReference(path = "cp2"),
                        ),
                        storage = ArtifactStorageType.Gcs("test-bucket"),
                    )
                )
            )
        }
        workflowClient.apply {
            every {
                workflowClient.newWorkflowStub(
                    AgentSessionWorkflow::class.java,
                    "test-session-id"
                )
            } returns sessionWorkflow
        }

        val ctx = FederatedProtocolContext(gatewayEndpoint = "http://test-gateway:8080")
        val protocol = FederatedProtocol(ctx, workflowClient)
        val response = protocol.assignTasks(performMultipleTaskAssignmentsRequest {
            taskNames.addAll(listOf("t1", "t2"))
            sessionId = "test-session-id"
        })

        verify { sessionWorkflow.assign(AgentAssignment(taskIds = listOf("t1", "t2"))) }
        assertEquals(2, response.taskAssignmentsCount)
        response.taskAssignmentsList[0].apply {
            assertEquals("test-session-id", sessionId)
            assertEquals("test-session-id", aggregationId)
            assertEquals("t1", taskName)
            assertEquals("http://test-gateway:8080", aggregationDataForwardingInfo.targetUriPrefix)
            assertEquals("cp1", initCheckpoint.inlineResource.data.toStringUtf8())
            assertEquals("plan", plan.inlineResource.data.toStringUtf8())
        }

        response.taskAssignmentsList[1].apply {
            assertEquals("test-session-id", sessionId)
            assertEquals("test-session-id", aggregationId)
            assertEquals("t2", taskName)
            assertEquals("http://test-gateway:8080", aggregationDataForwardingInfo.targetUriPrefix)
            assertEquals("https://storage.googleapis.com/test-bucket/cp2", initCheckpoint.uri)
            assertEquals("https://storage.googleapis.com/test-bucket/plan", plan.uri)
        }
    }

    @Test
    fun testStartDataUploadReturnsCorrectResponse() = runTest {
        val sessionWorkflow = mockk<AgentSessionWorkflow>().apply {
            every { getTasks(any()) } returns AgentTasks(
                tasks = listOf(
                    AgentTask(
                        taskId = "task-1",
                        iterationId = "iter-1",
                        computation = Computation(
                            targetCheckpoint = ArtifactReference(path = "checkpoints/result.ckpt"),
                            workDir = "work"
                        ),
                        storage = ArtifactStorageType.Gcs("test-bucket"),
                    )
                )
            )
        }

        workflowClient.apply {
            every {
                newWorkflowStub(AgentSessionWorkflow::class.java, "session-123")
            } returns sessionWorkflow
        }

        val ctx = FederatedProtocolContext(gatewayEndpoint = "http://test-gateway:8080")
        val protocol = FederatedProtocol(ctx, workflowClient)

        val response = protocol.startDataUpload(startAggregationDataUploadRequest {
            aggregationId = "session-123"
            authorizationToken = "task-1"
        })

        verify { sessionWorkflow.getTasks(AgentSessionTaskSelector(listOf("task-1"))) }

        response.apply {
            assertEquals("http://test-gateway:8080", aggregationProtocolForwardingInfo.targetUriPrefix)
            assertEquals("work/session-123/checkpoint", resource.resourceName)
            assertEquals(
                "https://storage.googleapis.com/test-bucket",
                resource.dataUploadForwardingInfo.targetUriPrefix
            )
            assertEquals("task-1", response.clientToken)
        }
    }

    @Test
    fun testStartDataUploadThrowsWhenTaskNotFound() = runTest {
        val sessionWorkflow = mockk<AgentSessionWorkflow>().apply {
            every { getTasks(any()) } returns AgentTasks(tasks = emptyList())
        }

        workflowClient.apply {
            every {
                newWorkflowStub(AgentSessionWorkflow::class.java, "session-456")
            } returns sessionWorkflow
        }

        val protocol = FederatedProtocol(FederatedProtocolContext(), workflowClient)

        val exception = assertFailsWith<IllegalArgumentException> {
            protocol.startDataUpload(startAggregationDataUploadRequest {
                aggregationId = "session-456"
                authorizationToken = "nonexistent-task"
            })
        }

        assertEquals("No task found for nonexistent-task in session-456", exception.message)
    }

    @Test
    fun testStartDataUploadThrowsWhenMultipleTasksFound() = runTest {
        val sessionWorkflow = mockk<AgentSessionWorkflow>().apply {
            every { getTasks(any()) } returns AgentTasks(
                tasks = listOf(
                    AgentTask(
                        taskId = "task-1",
                        iterationId = "iter-1",
                        computation = Computation(targetCheckpoint = ArtifactReference(path = "cp1")),
                        storage = ArtifactStorageType.Gcs("bucket1"),
                    ),
                    AgentTask(
                        taskId = "task-1",
                        iterationId = "iter-2",
                        computation = Computation(targetCheckpoint = ArtifactReference(path = "cp2")),
                        storage = ArtifactStorageType.Gcs("bucket2"),
                    )
                )
            )
        }

        workflowClient.apply {
            every {
                newWorkflowStub(AgentSessionWorkflow::class.java, "session-789")
            } returns sessionWorkflow
        }

        val protocol = FederatedProtocol(FederatedProtocolContext(), workflowClient)
        val exception = assertFailsWith<IllegalArgumentException> {
            protocol.startDataUpload(startAggregationDataUploadRequest {
                aggregationId = "session-789"
                authorizationToken = "task-1"
            })
        }

        assertEquals("No task found for task-1 in session-789", exception.message)
    }

    @Test
    fun testSubmitTaskResult() {
        val sessionWorkflow = mockk<AgentSessionWorkflow>().apply {
            every { submit(any()) } returns Unit
        }

        every {
            workflowClient.newWorkflowStub(
                AgentSessionWorkflow::class.java,
                "session-123"
            )
        } returns sessionWorkflow

        val protocol = FederatedProtocol(FederatedProtocolContext(), workflowClient)
        protocol.submitTaskResult(submitAggregationResultRequest {
            aggregationId = "session-123"
            clientToken = "task-1"
        })

        verify(exactly = 1) {
            sessionWorkflow.submit(TaskSubmission(taskId = "task-1"))
        }
    }
}