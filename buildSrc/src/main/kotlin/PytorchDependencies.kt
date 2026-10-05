package buildsrc.convention

import org.tomlj.Toml
import java.io.File

object PytorchDependencies {
  private const val ABI = "engine/pytorch/python/abi/agent/pyproject.toml"
  private val consumers = listOf(
    "engine/pytorch/python/sdk/pyproject.toml",
    "engine/pytorch/server/src/main/resources/pyproject.toml",
  )

  fun version(root: File): String {
    val expected = readVersion(root.resolve(ABI))
    for (path in consumers) {
      val actual = readVersion(root.resolve(path))
      require(actual == expected) { "$path: expected torch==$expected from $ABI, found torch==$actual" }
    }
    return expected
  }

  fun readVersion(file: File): String {
    val project = Toml.parse(file.readText())
    require(!project.hasErrors()) { "$file: invalid TOML: ${project.errors().joinToString()}" }
    val dependencies = project.getArray("project.dependencies")?.toList().orEmpty()
    val torch = dependencies.filterIsInstance<String>().filter {
      Regex("""(?i)^\s*torch(?=[\s\[<>=!~;@]|$)""").containsMatchIn(it)
    }
    require(torch.size == 1) { "$file: expected exactly one torch dependency in project.dependencies" }
    return Regex("""(?i)\s*torch\s*==\s*([0-9]+\.[0-9]+\.[0-9]+)\s*""")
      .matchEntire(torch.single())?.groupValues?.get(1)
      ?: error("$file: expected an exact torch==X.Y.Z release dependency, found '${torch.single()}'")
  }

  fun readProjectVersion(file: File): String {
    val project = Toml.parse(file.readText())
    require(!project.hasErrors()) { "$file: invalid TOML: ${project.errors().joinToString()}" }
    return project.getString("project.version")?.takeIf { it.isNotBlank() }
      ?: error("$file: missing project.version")
  }
}
