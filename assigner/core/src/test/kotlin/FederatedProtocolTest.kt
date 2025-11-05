import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionMetadata
import io.temporal.client.WorkflowOptions
import org.jetbrains.ifed.assigner.api.AgentSessionResult
import org.jetbrains.ifed.assigner.api.AgentSessionWorkflow
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec.TaskInfo.TaskAssignmentMode.TASK_ASSIGNMENT_MODE_MULTIPLE
import org.jetbrains.ifed.assigner.api.proto.clientVersion
import org.jetbrains.ifed.assigner.api.proto.eligibilityEvalTaskRequest
import org.jetbrains.ifed.assigner.core.FederatedProtocol
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.driver.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.stream.Stream

class FederatedProtocolTest {

    private val workflowClient: WorkflowClient = mockk()

    @Test
    fun testRequestEligibleTasksReturnsEmptyResponseWhenNoIterationsFound() {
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
    fun testEligibilityRequestPassesParametersCorrectly() {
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
    fun testRequestEligibleTasksFiltersOutIterationsWithVersionMismatch() {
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
    fun testRequestEligibleTasksFiltersInIterationsWithVersionMatch() {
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
    /*
    @Test
    fun `assignTasks returns response with session id`() {
        // Given
        val request = performMultipleTaskAssignmentsRequest {
            sessionId = "test-session-id"
        }

        // When
        val response = protocol.assignTasks(request)

        // Then
        assertNotNull(response)
        assertEquals(1, response.taskAssignmentsCount)
        assertEquals("test-session-id", response.taskAssignmentsList[0].sessionId)
    }

    @Test
    fun `startDataUpload returns response`() {
        // Given
        val request = startAggregationDataUploadRequest {
            aggregationId = "test-aggregation-id"
        }

        // When
        val response = protocol.startDataUpload(request)

        // Then
        assertNotNull(response)
    }

    @Test
    fun `submitTaskResult returns response`() {
        // Given
        val request = submitAggregationResultRequest {
            aggregationId = "test-aggregation-id"
        }

        // When
        val response = protocol.submitTaskResult(request)

        // Then
        assertNotNull(response)
    }

    @Test
    fun `abortTask returns response`() {
        // Given
        val request = abortAggregationRequest {
            aggregationId = "test-aggregation-id"
        }

        // When
        val response = protocol.abortTask(request)

        // Then
        assertNotNull(response)
    }*/
}