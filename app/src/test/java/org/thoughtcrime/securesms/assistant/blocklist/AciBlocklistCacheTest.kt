/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import okhttp3.Call
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AciBlocklistCacheTest {
  private var now = 0L
  private val client = mockk<Call.Factory>()
  private val cache = BlocklistCache(client) { now }
  private var remoteBody = FIRST_ACI
  private var remoteCode = 200
  private var offline = false
  private val requests = mutableListOf<Request>()

  @Before
  fun setUp() {
    every { client.newCall(any()) } answers {
      val request = firstArg<Request>()
      requests += request
      mockk<Call> {
        every { execute() } answers {
          if (offline) throw IOException("offline")
          Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(remoteCode).message("test")
            .body(remoteBody.toResponseBody()).build()
        }
      }
    }
  }

  @Test
  fun `a failed refresh does not extend the five minute cache lifetime`() {
    assertEquals(setOf(FIRST_ACI), cache.get())
    now = 299_999L
    offline = true
    assertNull(cache.refresh())
    assertEquals(setOf(FIRST_ACI), cache.get())
    assertEquals(2, requests.size)

    offline = false
    remoteBody = SECOND_ACI
    now++
    assertEquals(setOf(SECOND_ACI), cache.get())
    assertEquals(3, requests.size)
  }

  @Test
  fun `a successful report invalidates the last download immediately`() {
    cache.get()
    cache.invalidate()
    assertNull(cache.cached())
    remoteBody = SECOND_ACI
    assertEquals(setOf(SECOND_ACI), cache.get())
  }

  @Test
  fun `forced scans detect successive manual changes inside the normal cache interval`() {
    assertEquals(setOf(FIRST_ACI), cache.get(forceRefresh = true))
    remoteBody = SECOND_ACI
    assertEquals(setOf(FIRST_ACI), cache.get())
    assertEquals(1, requests.size)

    assertEquals(setOf(SECOND_ACI), cache.get(forceRefresh = true))
    remoteBody = "$FIRST_ACI,$SECOND_ACI"
    assertEquals(setOf(FIRST_ACI, SECOND_ACI), cache.get(forceRefresh = true))
    assertEquals(3, requests.size)
    requests.forEach { assertEquals("no-cache", it.header("Cache-Control")) }
    assertEquals(setOf(FIRST_ACI, SECOND_ACI), cache.cached())
  }

  @Test
  fun `successful empty download removes cached entries`() {
    cache.get(forceRefresh = true)
    remoteBody = ""
    assertEquals(emptySet<String>(), cache.get(forceRefresh = true))
    assertEquals(emptySet<String>(), cache.cached())
    assertEquals(2, requests.size)
  }

  @Test
  fun `failed forced checks retain last good snapshot and allow another immediate attempt`() {
    cache.get(forceRefresh = true)
    offline = true
    assertEquals(setOf(FIRST_ACI), cache.get(forceRefresh = true))
    offline = false
    remoteCode = 503
    assertEquals(setOf(FIRST_ACI), cache.get(forceRefresh = true))
    remoteCode = 200
    remoteBody = SECOND_ACI
    assertEquals(setOf(SECOND_ACI), cache.get(forceRefresh = true))
    assertEquals(4, requests.size)
  }

  @Test
  fun `destructive cleanup requires a fresh download and preserves the cache on failure`() {
    assertEquals(setOf(FIRST_ACI), cache.get())
    offline = true
    assertNull(cache.refresh())
    assertEquals(setOf(FIRST_ACI), cache.cached())
    offline = false
    remoteBody = ""
    assertEquals(emptySet<String>(), cache.refresh())
    assertEquals(3, requests.size)
    requests.drop(1).forEach { assertEquals("no-cache", it.header("Cache-Control")) }
  }

  @Test
  fun `failed first check leaves cache unavailable`() {
    offline = true
    assertEquals(emptySet<String>(), cache.get(forceRefresh = true))
    assertNull(cache.cached())
  }

  companion object {
    private const val FIRST_ACI = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private const val SECOND_ACI = "11111111-2222-4333-8444-555555555555"
  }
}
