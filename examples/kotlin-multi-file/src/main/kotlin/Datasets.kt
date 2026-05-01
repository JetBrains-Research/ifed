/**
 * Dataset records for the multi-file plan.
 *
 * Lives in its own file purely as a layout choice — the IFED Kotlin
 * loader compiles every `.kt` file under `src/main/kotlin/` into a
 * single module, so all top-level declarations across files share the
 * same package scope and no imports are needed between them.
 */

data class SelfTestRecord(
  val count: Int
)
