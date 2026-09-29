package org.jetbrains.ifed.common.std

import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ResourceScopeTest {
  @Test
  fun `failed acquisition closes earlier resources`() {
    var closed = 0
    val failure = IllegalStateException("open failed")
    val caught = assertFailsWith<IllegalStateException> {
      ResourceScope().use { scope ->
        scope.open { AutoCloseable { closed++ } }
        scope.open<AutoCloseable> { throw failure }
      }
    }
    assertSame(failure, caught)
    assertEquals(1, closed)
  }

  @Test
  fun `all resources close in reverse order despite close failures`() {
    val closed = mutableListOf<Int>()
    val first = IllegalStateException("first")
    val second = IllegalArgumentException("second")
    val scope = ResourceScope()
    scope.open { AutoCloseable { closed.add(1) } }
    scope.open { AutoCloseable { closed.add(2); throw second } }
    scope.open { AutoCloseable { closed.add(3); throw first } }
    assertSame(first, assertFailsWith<IllegalStateException> { scope.close() })
    assertEquals(listOf(3, 2, 1), closed)
    assertEquals(listOf(second), first.suppressed.toList())
    scope.close()
    assertEquals(3, closed.size)
  }

  @Test
  fun `cancellation remains primary when closing also fails`() {
    val cancelled = CancellationException("cancelled")
    val cleanup = IllegalStateException("close failed")
    val caught = assertFailsWith<CancellationException> {
      ResourceScope().use { scope ->
        scope.open { AutoCloseable { throw cleanup } }
        throw cancelled
      }
    }
    assertSame(cancelled, caught)
    assertEquals(listOf(cleanup), caught.suppressed.toList())
  }

  @Test
  fun `closed scope rejects acquisition before opening anything`() {
    val scope = ResourceScope()
    scope.close()
    var opened = false
    assertFailsWith<IllegalStateException> {
      scope.open { opened = true; AutoCloseable {} }
    }
    assertEquals(false, opened)
  }
}
