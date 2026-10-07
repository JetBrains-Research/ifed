package buildsrc.convention

import java.io.File

object BridgeAbiLock {
  fun update(file: File, version: String, hash: String) {
    val lines = file.takeIf { it.exists() }?.readLines().orEmpty()
    if (file.exists()) {
      val entries = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
      val locked = entries.singleOrNull()?.split(Regex("\\s+"))
      require(locked != null && locked.size == 2) { "$file is malformed" }
      require(locked[1] == hash || locked[0] != version) {
        "Bridge sources changed but ifed-agent-abi is still $version. " +
          "Bump project.version in engine/pytorch/python/abi/agent/pyproject.toml before updating the lock."
      }
    }
    val header = lines.takeWhile { it.isBlank() || it.trimStart().startsWith("#") }
    file.writeText((header + "$version $hash").joinToString("\n") + "\n")
  }
}
