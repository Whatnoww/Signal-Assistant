/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PersistentLoggerTest {
  private val requests = PersistentLogger.LogRequests<Int>(capacity = 3)

  @Test
  fun `a flush includes pending requests even if the previous batch finished`() {
    assertTrue(requests.blockForFlushed(0))
    requests.add(1)
    val buffer = requests.blockForRequests(ArrayDeque())
    requests.add(2)
    buffer.clear()
    requests.notifyFlushed()
    assertFalse(requests.blockForFlushed(0))
    assertEquals(listOf(2), requests.blockForRequests(buffer))
    requests.notifyFlushed()
    assertTrue(requests.blockForFlushed(0))
  }

  @Test(timeout = 2000)
  fun `a missing writer times out after taking a batch`() {
    requests.add(1)
    requests.blockForRequests(ArrayDeque())
    assertFalse(requests.blockForFlushed(20))
  }

  @Test
  fun `writer exit releases all waiters without reporting a successful flush`() {
    requests.add(1)
    requests.blockForRequests(ArrayDeque())
    val waiters = List(3) {
      FutureTask { requests.blockForFlushed(30_000) }.also { thread(isDaemon = true, block = it::run) }
    }
    requests.writerStopped()
    waiters.forEach { assertFalse(it.get(1, TimeUnit.SECONDS)) }
    assertFalse(requests.blockForFlushed(0))
  }

  @Test
  fun `a stalled writer retains only the newest queued entries`() {
    repeat(10_000) { requests.add(it) }
    assertEquals(listOf(9997, 9998, 9999), requests.blockForRequests(ArrayDeque()))
    assertEquals(9997L, requests.droppedBeforeBatch)
    requests.notifyFlushed()
    assertTrue(requests.blockForFlushed(0))
    requests.add(10_000)
    assertEquals(listOf(10_000), requests.blockForRequests(ArrayDeque()))
    assertEquals(0L, requests.droppedBeforeBatch)
  }
}
