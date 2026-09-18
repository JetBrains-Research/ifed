package org.jetbrains.ifed.engine.pytorch.server

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("pytorch")
class AgentStateInputPytorchTest {
  @TempDir lateinit var tmp: Path

  @Test
  fun checkedStatesLoadThroughEverySupportedDecoder() {
    python("""
      import pathlib, pickle, torch, zipfile
      from typing import NamedTuple
      from ifed.compiler.codec import save_state
      class State(NamedTuple):
          weights: torch.Tensor
          label: str
      state = State(torch.arange(12).reshape(3, 4), 'x' * 10000)
      pathlib.Path('ifed').write_bytes(b'IFED\x01\x00\x00\x00' + torch._C._pickle_save(tuple(state)))
      pathlib.Path('cpkl').write_bytes(b'CPKL\x00\x00\x00\x00' + pickle.dumps(tuple(state)))
      save_state(state, 'legacy')
      for name, offset in [('ifed', 8), ('legacy', 0)]:
          original = pathlib.Path(name).read_bytes()
          import io
          with zipfile.ZipFile(io.BytesIO(original[offset:])) as source:
              target = io.BytesIO()
              with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_DEFLATED) as output:
                  for entry in source.infolist():
                      output.writestr(entry.filename, source.read(entry))
              pathlib.Path(name + '-compressed').write_bytes(original[:offset] + target.getvalue())
    """.trimIndent())
    val names = listOf("ifed", "cpkl", "legacy", "ifed-compressed", "legacy-compressed")
    names.forEach {
      try {
        prepareAgentState(tmp.resolve(it), tmp.resolve("$it.checked"))
      } catch (error: Exception) {
        throw AssertionError("Failed to prepare $it", error)
      }
    }
    python("""
      import torch
      from ifed.phases import load_state
      for name in ${names.joinToString(prefix = "[", postfix = "]") { "'$it.checked'" }}:
          weights, label = load_state(name)
          assert torch.equal(weights, torch.arange(12).reshape(3, 4)), name
          assert label == 'x' * 10000, name
    """.trimIndent())
  }

  private fun python(code: String) {
    val script = Files.createTempFile(tmp, "check-", ".py")
    Files.writeString(script, code)
    val output = tmp.resolve("python.log")
    val python = Path.of(System.getProperty("pytorch.test.venv")).resolve("bin/python")
    val process = ProcessBuilder(python.toString(), script.toString())
      .directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
    val completed = process.waitFor(60, TimeUnit.SECONDS)
    if (!completed) process.destroyForcibly()
    assertTrue(completed, "Python state check timed out")
    assertEquals(0, process.exitValue(), Files.readString(output))
  }
}
