/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.github.blocklistEntries
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

/** Scans may use the last known list on failure. Destructive cleanup requires a successful refresh. */
internal class BlocklistCache(private val client: Call.Factory, private val now: () -> Long = System::currentTimeMillis) {
  companion object {
    private const val URL = "https://raw.githubusercontent.com/Whatnoww/ACI-Blocklist/refs/heads/main/blocklist"
    private val TTL = 5.minutes.inWholeMilliseconds
    private val TAG = Log.tag(BlocklistCache::class.java)
    val shared = BlocklistCache(OkHttpClient())
  }

  private data class Snapshot(val entries: Set<String>, val fetchedAt: Long)

  @Volatile private var snapshot: Snapshot? = null

  fun cached(): Set<String>? = snapshot?.entries

  fun invalidate() {
    snapshot = null
  }

  fun get(forceRefresh: Boolean = false): Set<String> {
    snapshot?.let { if (!forceRefresh && now() - it.fetchedAt < TTL) return it.entries }
    return download(forceRefresh) ?: cached().orEmpty()
  }

  /** Null means the request failed. An empty set is a valid response. */
  fun refresh(): Set<String>? = download(forceRefresh = true)

  private fun download(forceRefresh: Boolean): Set<String>? {
    return try {
      val request = Request.Builder().url(URL)
        .apply { if (forceRefresh) cacheControl(CacheControl.FORCE_NETWORK) }
        .build()
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
        val entries = blocklistEntries(response.body.string()).toSet()
        snapshot = Snapshot(entries, now())
        Log.i(TAG, "Downloaded ${entries.size} blocklisted ACIs")
        entries
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to download Blocklist", e)
      null
    }
  }
}
