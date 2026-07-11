package org.jetbrains.ifed.fixture

// Varied constructs the surface probe must handle distinctly — asserted by versions/test_surface.py.

/** Public class: `visible`/`field` are part of the api; `hidden` (private) must NOT be. */
class PublicClass {
  fun visible(): Int = 1
  val field: String = "x"
  private fun hidden(): Int = 2
}

/** Interface: its methods are abstract -> members carry required=true (adding one would break implementors). */
interface AbstractApi {
  fun required(): Int
}

/** Data class: the compiler-generated `componentN()` / `copy()` noise must be dropped; `a`/`b` kept. */
data class Dto(val a: Int, val b: String)

/** Top-level private class -> package-private in bytecode -> excluded from the surface entirely. */
private class Hidden {
  fun nope(): Int = 0
}
