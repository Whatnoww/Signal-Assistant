/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

class RetentionDiagnosticsTest {
  private val minute = TimeUnit.MINUTES.toMillis(1)
  private val references = mutableListOf<WeakReference<Any>>()
  private val objects = mutableListOf<Any>()
  private val samples = RetentionDiagnostics.Samples { value ->
    // Keep references under test control so no assertion depends on when the VM runs GC.
    objects.add(value)
    WeakReference(value).also(references::add)
  }

  @Test
  fun `counts exclude recent expired and uncollected markers`() {
    samples.record(Any(), 0)
    assertEquals("0/0", samples.counts(2 * minute))
    references.last().clear()
    assertEquals("0/0", samples.counts(minute))
    assertEquals("1/1", samples.counts(2 * minute))
    references.first().clear()
    assertEquals("0/1", samples.counts(2 * minute))
    assertEquals("0/0", samples.counts(16 * minute))
  }

  @Test
  fun `a burst produces only one sample per minute and old samples rotate out`() {
    repeat(60) { index ->
      repeat(1000) { samples.record(Any(), index * minute) }
      references.last().clear()
    }
    assertEquals(120, references.size)
    assertEquals("14/14", samples.counts(60 * minute))
  }
}
