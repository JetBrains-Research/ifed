package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.jetbrains.ifed.engine.sandbox.isolation.api.WorkerHardening

class LinuxWorkerHardening : WorkerHardening {
  override fun harden() = SeccompLock.lock()
}
