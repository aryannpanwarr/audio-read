package com.audioreadnative.kokoro

import java.io.File

/**
 * Keeps Kokoro on the phone's fast cores.
 *
 * Phones mix fast and slow cores; a slow core is roughly a fifth of a fast one.
 * Left alone, Android may put synthesis threads on slow cores, which on a
 * mid-range phone is the difference between 3x real time and barely keeping up.
 */
internal object CpuAffinity {
  init {
    System.loadLibrary("audioread_espeak")
  }

  /** Pin thread [tid] (0 = the caller). Returns 0, or the errno from sched_setaffinity. */
  @JvmStatic external fun pinThread(tid: Int, cpus: IntArray): Int

  fun pinCurrentThread(cpus: IntArray) = pinThread(0, cpus)

  /**
   * Pin every thread of this process named [name] to [cpus]. ONNX Runtime
   * resets its workers' affinity to all cores (its own affinity setting has no
   * effect on Android), and its workers inherit the name of the thread that
   * created the session, so this finds them by name. Returns how many it pinned.
   */
  fun pinThreadsNamed(name: String, cpus: IntArray): Int =
    File("/proc/self/task").listFiles().orEmpty().count { task ->
      val tid = task.name.toIntOrNull() ?: return@count false
      val comm = runCatching { File(task, "comm").readText().trim() }.getOrNull()
      comm == name && runCatching { pinThread(tid, cpus) == 0 }.getOrDefault(false)
    }

  /** The [count] fastest CPU ids, by maximum clock; empty if unknown. */
  fun fastest(count: Int): List<Int> {
    val cpus = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { id ->
      runCatching {
        id to File("/sys/devices/system/cpu/cpu$id/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
      }.getOrNull()
    }
    return cpus.sortedWith(compareByDescending<Pair<Int, Long>> { it.second }.thenByDescending { it.first })
      .take(count)
      .map { it.first }
  }

  /** "name: allowed cpus" for this process's threads matching [prefix], for the log. */
  fun describeThreads(prefix: String): String =
    File("/proc/self/task").listFiles().orEmpty().mapNotNull { task ->
      val name = runCatching { File(task, "comm").readText().trim() }.getOrNull() ?: return@mapNotNull null
      if (!name.startsWith(prefix)) return@mapNotNull null
      val allowed = runCatching {
        File(task, "status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list") }?.substringAfter(':')?.trim()
      }.getOrNull()
      "$name=$allowed"
    }.joinToString(", ")
}
