package org.jetbrains.ifed.agent.api

/**
 * Provenance of a native-backed probe, logged once at startup. Which library an implementation actually
 * linked against is a host-side fact the agent build cannot pin, so it belongs in the agent's own log
 * rather than being inferred from a crash.
 */
interface NativeProbe {
  fun describe(): String = this::class.java.name
}

/**
 * CPU counters the load-aware scheduler samples.
 *
 * Implemented outside the agent core on purpose: a host that ships its own copy of the native library (an
 * IDE bundling oshi, which in turn binds to the IDE's JNA) supplies a reader compiled against the copy it
 * ships. The agent then neither pins that version nor breaks when the host moves or drops it — with no
 * source configured the scheduler simply stops yielding to user load.
 */
interface CpuStatsSource : NativeProbe {
  /** Busy and idle time summed over all logical cores, in milliseconds since boot. */
  fun getTotalBusyAndIdleCount(): Pair<Long, Long>

  /** CPU time consumed by [pid], in milliseconds; 0 when the process is gone. */
  fun getProcessBusyCount(pid: Long): Long
}

/** GPU facts the JDK does not expose. Host-supplied for the same reason as [CpuStatsSource]. */
interface HardwareProbe : NativeProbe {
  /** null when no adapter is visible, or when the probe cannot read one. */
  fun gpu(): GpuInfo?
}

data class GpuInfo(
  val name: String?,
  val memoryMb: Long?,
)
