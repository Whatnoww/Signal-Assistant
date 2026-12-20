/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.util

import io.reactivex.rxjava3.exceptions.OnErrorNotImplementedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class SignalUncaughtExceptionHandlerTest {
  private val delivered = mutableListOf<Pair<Thread, Throwable>>()
  private val original = Thread.UncaughtExceptionHandler { thread, error -> delivered.add(thread to error) }

  private fun handler(report: (Throwable) -> Unit) = object : SignalUncaughtExceptionHandler(original) {
    override fun reportCrash(e: Throwable) = report(e)
  }

  @Test
  fun `direct and wrapped heap failures bypass persistence and preserve the original error`() {
    val thread = Thread.currentThread()
    val oom = OutOfMemoryError()
    val wrapped = Error("coroutine failed", IllegalStateException(oom))
    var reports = 0
    val handler = handler { reports++ }
    handler.uncaughtException(thread, oom)
    handler.uncaughtException(thread, wrapped)
    assertEquals(0, reports)
    assertEquals(listOf(thread to oom, thread to wrapped), delivered)
  }

  @Test
  fun `a secondary failure saving the crash cannot swallow or replace it`() {
    val error = IllegalStateException()
    handler { throw OutOfMemoryError() }.uncaughtException(Thread.currentThread(), error)
    assertSame(error, delivered.single().second)
  }

  @Test(timeout = 5000)
  fun `a stuck writer cannot prevent delegation to Android`() {
    val error = IllegalStateException()
    val interrupted = CountDownLatch(1)
    val handler = handler {
      try {
        CountDownLatch(1).await()
      } catch (e: InterruptedException) {
        interrupted.countDown()
      }
    }
    handler.uncaughtException(Thread.currentThread(), error)
    assertSame(error, delivered.single().second)
    assertTrue(interrupted.await(1, TimeUnit.SECONDS))
  }

  @Test
  fun `ordinary Rx crashes are unwrapped and the existing SSL exception handling is preserved`() {
    val error = IllegalArgumentException("bad value")
    val reports = mutableListOf<Throwable>()
    val handler = handler { reports.add(it) }
    handler.uncaughtException(Thread.currentThread(), SSLException("SSL"))
    handler.uncaughtException(Thread.currentThread(), OnErrorNotImplementedException(error))
    assertSame(error, reports.single())
    assertSame(error, delivered.single().second)
  }
}
