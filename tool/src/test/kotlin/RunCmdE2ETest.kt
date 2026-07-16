package org.jetbrains.ifed.tool

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("slow")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class RunCmdE2ETest {
  @TempDir
  lateinit var tmpDir: Path

  private val processes = mutableListOf<IFedProcess>()

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
  }

  @Test
  fun `run uses task venv acknowledges reporting and reaps a SIGTERM resistant child`() {
    val taskDir = tmpDir.resolve("task")
    val script = taskDir.resolve("main.py")
    val pidFile = taskDir.resolve("child.pid")
    val taskPython = taskDir.resolve(".venv/bin/python")
    Files.createDirectories(taskPython.parent)
    Files.writeString(
      taskPython,
      """
      #!/bin/sh
      export IFED_TEST_TASK_VENV=1
      exec python3 "$@"
      """.trimIndent(),
    )
    taskPython.toFile().setExecutable(true)
    Files.writeString(
      script,
      """
      import json
      import os
      import signal
      import socket
      import struct
      import time

      def recv_exact(sock, size):
          data = b""
          while len(data) < size:
              chunk = sock.recv(size - len(data))
              if not chunk:
                  raise RuntimeError("reporting connection closed")
              data += chunk
          return data

      def exchange(sock, frame):
          raw = json.dumps(frame).encode()
          sock.sendall(struct.pack("!I", len(raw)) + raw)
          size = struct.unpack("!I", recv_exact(sock, 4))[0]
          return json.loads(recv_exact(sock, size))

      host, port = os.environ["IFED_RUN_REPORT"].split(":")
      report = socket.create_connection((host, int(port)))
      hello = exchange(report, {"type": "hello", "token": os.environ["IFED_RUN_TOKEN"], "version": [1, 0]})
      ack = exchange(report, {"type": "runner-test", "eventId": "runner-test-1", "seq": 1})
      assert hello["type"] == "hello-ack"
      assert ack["type"] == "ack"
      assert host == "127.0.0.1"
      assert os.environ["IFED_TEST_TASK_VENV"] == "1"
      open(${pythonString(pidFile)}, "w").write(str(os.getpid()))
      signal.signal(signal.SIGTERM, lambda *_: None)
      print("runner-ready reporting-ack task-venv", flush=True)
      while True:
          time.sleep(0.1)
      """.trimIndent(),
    )

    val process = ifed(
      "run --server http://127.0.0.1:1 --plain $script --",
      join = false,
    )
    processes += process
    process.awaitOutput("runner-ready reporting-ack task-venv")
    val childPid = Files.readString(pidFile).trim().toLong()

    process.sendSigint()
    process.awaitCompletion(timeoutMs = 30_000)

    assertEquals(130, process.exitCode())
    assertFalse(ProcessHandle.of(childPid).map { it.isAlive }.orElse(false))
    assertTrue(process.output().contains("runner-ready reporting-ack task-venv"))
  }

  private fun pythonString(path: Path): String = "'${path.toString().replace("'", "\\'")}'"
}