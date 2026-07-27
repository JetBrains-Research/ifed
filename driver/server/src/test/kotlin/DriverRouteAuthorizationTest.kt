import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.service.driverRoutes
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

// Tenancy is enforced by a check, so every registered driver route must resolve a principal.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DriverRouteAuthorizationTest {

    // Routes that are deliberately reachable without an identity (health/metrics live outside driverRoutes).
    private val publicRoutes = emptySet<String>()

    // Exact set: a diff here means either an unguarded new route or a broken enumeration regex.
    private val expectedEndpoints: Set<Pair<String, String>> = setOf(
        "POST" to "/driver/v1/tasks",
        "GET"  to "/driver/v1/tasks/probe",
        "POST" to "/driver/v1/tasks/probe:cancel",
        "GET"  to "/driver/v1/uploads",
    )

    private val stubDriver = object : ScopedDriver {
        override suspend fun createTask(task: FederatedTask, principal: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = "stub", result = null, error = null)

        override suspend fun getTaskStatus(taskId: String, principal: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null)

        override suspend fun abortTask(taskId: String, force: Boolean, principal: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)

        override suspend fun getUploads(targets: List<String>, principal: String): ArtifactUploadResponse =
            ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
            )
    }

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var port: Int = 0
    private lateinit var client: HttpClient

    @BeforeAll
    fun setUp() {
        server = embeddedServer(Netty, port = 0) {
            routing { driverRoutes(stubDriver, requirePrincipal = true) }
        }.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    private data class Endpoint(val method: HttpMethod, val path: String)

    private val methodSuffix = Regex("""/\(method:([A-Z]+)\)$""")
    private val pathParam = Regex("""\{[^}]+}""")

    private fun registeredEndpoints(): List<Endpoint> =
        server.application.plugin(RoutingRoot).getAllRoutes().mapNotNull { route ->
            val rendered = route.toString()
            val match = methodSuffix.find(rendered) ?: return@mapNotNull null
            val path = rendered.removeRange(match.range).ifEmpty { "/" }
            Endpoint(HttpMethod.parse(match.groupValues[1]), pathParam.replace(path, "probe"))
        }

    @Test
    fun `route enumeration returns the exact expected set of task-scoped endpoints`() {
        // If this fails: either the regex broke (silent degradation) or a route was added/removed.
        val found = registeredEndpoints()
            .filterNot { it.path in publicRoutes }
            .map { it.method.value to it.path }
            .toSet()

        val missing = expectedEndpoints - found
        val unexpected = found - expectedEndpoints

        assertTrue(missing.isEmpty()) {
            "Route enumeration missed known endpoints (regex may be broken or routes were removed): $missing\n" +
                "All found: $found"
        }
        assertTrue(unexpected.isEmpty()) {
            "Route enumeration found unexpected endpoints not in expectedEndpoints or publicRoutes: $unexpected\n" +
                "Add to expectedEndpoints (with a guard) or publicRoutes (with a justification)."
        }
    }

    @Test
    fun `every registered driver route rejects a request with no principal`() = runTest {
        val endpoints = registeredEndpoints().filterNot { it.path in publicRoutes }
        // Guard against a broken regex: we know the expected count.
        assertEquals(
            expectedEndpoints.size, endpoints.size,
            "Expected exactly ${expectedEndpoints.size} endpoints; got ${endpoints.size}. " +
                "Route-enumeration regex may be broken or a route was added without updating expectedEndpoints."
        )

        for (endpoint in endpoints) {
            val response: HttpResponse = client.request("http://localhost:$port${endpoint.path}") {
                method = endpoint.method
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(
                HttpStatusCode.Unauthorized,
                response.status,
                "${endpoint.method.value} ${endpoint.path} must resolve a principal (fail-closed 401), " +
                    "or be added to publicRoutes with a reason",
            )
        }
    }
}
