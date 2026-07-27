import org.jetbrains.ifed.driver.api.http.DEFAULT_PRINCIPAL
import org.jetbrains.ifed.driver.api.http.separationGroupKeyOf
import org.jetbrains.ifed.driver.api.http.uploadPrefix
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

// Unit tests for the principal-derived namespaces — pure SHA-256 over the caller's email.
class PrincipalScopeTest {

    private val principalA = "alice@example.com"
    private val principalB = "bob@example.com"

    @Test
    fun `separationGroupKeyOf same inputs returns same value`() {
        assertEquals(separationGroupKeyOf(principalA, "nightly"), separationGroupKeyOf(principalA, "nightly"))
    }

    @Test
    fun `separationGroupKeyOf different principals same key produces different hashes`() {
        // load-bearing: a tenant must NOT be able to collide with another tenant's separation group
        assertNotEquals(separationGroupKeyOf(principalA, "nightly"), separationGroupKeyOf(principalB, "nightly"))
    }

    @Test
    fun `separationGroupKeyOf same principal different client keys produces different hashes`() {
        assertNotEquals(separationGroupKeyOf(principalA, "nightly"), separationGroupKeyOf(principalA, "weekly"))
    }

    @Test
    fun `separationGroupKeyOf result is exactly 32 hex characters`() {
        assertEquals(32, separationGroupKeyOf(principalA, "key").length)
    }

    @Test
    fun `separationGroupKeyOf result contains only lowercase hex digits`() {
        assert(separationGroupKeyOf(principalA, "key").matches(Regex("[0-9a-f]+")))
    }

    @Test
    fun `uploadPrefix for DEFAULT_PRINCIPAL uses literal local tag`() {
        assert(uploadPrefix(DEFAULT_PRINCIPAL).contains("local")) {
            "DEFAULT_PRINCIPAL upload prefix must use the literal tag 'local', got: ${uploadPrefix(DEFAULT_PRINCIPAL)}"
        }
        assertEquals("uploads/local/", uploadPrefix(DEFAULT_PRINCIPAL))
    }

    @Test
    fun `uploadPrefix for non-default principal embeds a 16-char hex tag`() {
        val prefix = uploadPrefix(principalA)
        val tag = prefix.removePrefix("uploads/").removeSuffix("/")
        assertEquals(16, tag.length, "non-default principal tag must be 16 hex chars, got: $tag")
        assert(tag.matches(Regex("[0-9a-f]+")))
    }

    @Test
    fun `uploadPrefix two different principals produce different prefixes`() {
        assertNotEquals(uploadPrefix(principalA), uploadPrefix(principalB))
    }

    @Test
    fun `uploadPrefix is stable across calls`() {
        assertEquals(uploadPrefix(principalA), uploadPrefix(principalA))
    }

    @Test
    fun `separationGroupKeyOf separates the principal from the client key`() {
        // Without a domain separator, ("ab", "c") and ("a", "bc") would hash to the same group.
        assertNotEquals(separationGroupKeyOf("ab", "c"), separationGroupKeyOf("a", "bc"))
    }
}
