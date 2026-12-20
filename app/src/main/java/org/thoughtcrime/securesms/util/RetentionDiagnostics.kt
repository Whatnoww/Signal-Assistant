/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.util

import android.os.SystemClock
import org.signal.core.util.logging.Log
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

/** Sample objects during ongoing discovery. Never request GC or log the objects themselves. */
internal object RetentionDiagnostics {
  private val minute = TimeUnit.MINUTES.toMillis(1)
  private val reportInterval = 5 * minute
  private const val MAX_SAMPLES = 15
  private var lastReport = 0L

  @Volatile
  private var activeUntil = 0L

  val groups = Samples()
  val messages = Samples()
  val conversationLists = Samples()

  /** Called by the single polling worker. Sampling expires when the worker stops. */
  fun onPoll() {
    val now = SystemClock.elapsedRealtime()
    if (activeUntil == 0L || now - lastReport > MAX_SAMPLES * minute) lastReport = now
    activeUntil = now + reportInterval
    if (now - lastReport < reportInterval) return
    lastReport = now

    val runtime = Runtime.getRuntime()
    val usedMiB = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    Log.i(
      "MemoryTracker",
      "Heap used=${usedMiB}MiB. Reachable/eligible samples aged 2–15 min, " +
        "groups=${groups.counts(now)}, messages=${messages.counts(now)}, replacedLists=${conversationLists.counts(now)}."
    )
  }

  class Samples(private val weak: (Any) -> WeakReference<Any> = { WeakReference(it) }) {
    private class Sample(val time: Long, val value: WeakReference<Any>, val marker: WeakReference<Any>)
    private val samples = ArrayDeque<Sample>()

    fun observe(value: Any) {
      if (activeUntil == 0L) return
      val now = SystemClock.elapsedRealtime()
      if (now < activeUntil) record(value, now)
    }

    @Synchronized
    fun record(value: Any, now: Long) {
      if (samples.isNotEmpty() && now - samples.last().time < minute) return
      if (samples.size == MAX_SAMPLES) samples.removeFirst()
      samples.addLast(Sample(now, weak(value), weak(Any())))
    }

    @Synchronized
    fun counts(now: Long): String {
      var eligible = 0
      var reachable = 0
      for (sample in samples) {
        // Only count samples whose unrelated, immediately disposable marker has been collected.
        if (now - sample.time in (2 * minute)..(MAX_SAMPLES * minute) && sample.marker.get() == null) {
          eligible++
          if (sample.value.get() != null) reachable++
        }
      }
      return "$reachable/$eligible"
    }
  }
}
