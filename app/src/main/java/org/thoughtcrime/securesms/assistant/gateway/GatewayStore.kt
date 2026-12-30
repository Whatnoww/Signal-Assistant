/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import android.content.ContentValues
import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import org.json.JSONObject
import org.signal.core.util.logging.Log
import org.signal.storage.database.DatabaseSecretProvider
import org.signal.storage.database.SqlCipherDatabaseHook
import org.signal.storage.database.SqlCipherErrorHandler
import org.signal.storage.database.SqlCipherLibraryLoader
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

internal data class GroupReplyDelivery(val privately: Boolean, val responseAt: Long)
internal data class BlocklistInvite(val announced: Boolean = false, val listed: Boolean = false)

/** Own physical database and migrations; never joins or changes Signal's database schema. */
internal class GatewayDatabase(application: Application) : SQLiteOpenHelper(
  application, NAME, DatabaseSecretProvider.getOrCreateDatabaseSecret(application).asHex(), null, 5, 0,
  SqlCipherErrorHandler(application, NAME), SqlCipherDatabaseHook(), true
) {
  override fun onCreate(db: SQLiteDatabase) = GatewayStore.createSchema(db)
  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = GatewayStore.upgradeSchema(db, oldVersion, newVersion)
  companion object {
    const val NAME = "signal-assistant-gateway.db"
    @Volatile private var instance: GatewayStore? = null
    fun get(application: Application): GatewayStore = instance ?: synchronized(this) {
      instance ?: run {
        SqlCipherLibraryLoader.load()
        GatewayStore(GatewayDatabase(application).writableDatabase).also { instance = it }
      }
    }
  }
}

/** All read/modify/write decisions use SQL transactions, not read-then-write thread timing. */
internal class GatewayStore(private val db: SupportSQLiteDatabase) {
  @Synchronized
  fun <T> transaction(block: () -> T): T {
    db.beginTransaction()
    try {
      val result = block()
      db.setTransactionSuccessful()
      return result
    } finally { db.endTransaction() }
  }

  fun requests(): List<GatewayRequest> = db.query("SELECT * FROM request ORDER BY id").use(::readRequests)

  /** Routing also watches finished requests with pending cleanup. It only needs the group IDs. */
  fun requestGroups(): Set<String> = db.query("SELECT source, room FROM request").use { cursor ->
    buildSet {
      while (cursor.moveToNext()) {
        add(cursor.getString(0))
        add(cursor.getString(1))
      }
    }
  }

  /** Keep the original request order across sources sharing a screening room. */
  fun activeReviews(room: String, aci: String): List<GatewayRequest> = db.query(
    "SELECT * FROM request WHERE room=? AND aci=? AND phase<>? ORDER BY id",
    arrayOf(room, aci, GatewayPhase.FINISHED.name)
  ).use(::readRequests)

  fun selectReview(room: String, aci: String, number: Long?): GatewayRequest? {
    val reviews = activeReviews(room, aci)
    return if (number == null) reviews.singleOrNull() else reviews.firstOrNull { it.number == number }
  }

  fun firstFinishedRequest(source: String, aci: String): GatewayRequest? = db.query(
    "SELECT * FROM request WHERE source=? AND aci=? AND phase=? ORDER BY id LIMIT 1",
    arrayOf(source, aci, GatewayPhase.FINISHED.name)
  ).use { if (it.moveToFirst()) readRequest(it) else null }

  private fun readRequests(cursor: Cursor): List<GatewayRequest> = buildList {
    while (cursor.moveToNext()) add(readRequest(cursor))
  }

  private fun readRequest(cursor: Cursor) = GatewayRequest(
    cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getLong(4),
    GatewayPhase.valueOf(cursor.getString(5)), cursor.getLong(6), JSONObject(cursor.getString(7))
  )

  fun request(id: Long): GatewayRequest? = db.query("SELECT * FROM request WHERE id=?", arrayOf(id)).use {
    if (it.moveToFirst()) readRequest(it) else null
  }

  /** Resolve one pending applicant using the request index, without decoding review data. */
  fun phaseForPoll(source: String, aci: String, generation: Long): GatewayPhase? {
    db.query("SELECT phase FROM request WHERE source=? AND aci=? AND generation=?", arrayOf(source, aci, generation)).use {
      if (it.moveToFirst()) return GatewayPhase.valueOf(it.getString(0))
    }
    // A snapshot without a timestamp cannot establish a new generation after manual finish.
    if (generation != 0L) return null
    return db.query("SELECT 1 FROM request WHERE source=? AND aci=? AND phase=? LIMIT 1", arrayOf(source, aci, GatewayPhase.FINISHED.name)).use {
      if (it.moveToFirst()) GatewayPhase.FINISHED else null
    }
  }

  /** Match GatewayRequest.active across every source using this applicant's screening room. */
  fun hasActiveReview(room: String, aci: String): Boolean = db.query(
    "SELECT 1 FROM request WHERE room=? AND aci=? AND phase<>? LIMIT 1",
    arrayOf(room, aci, GatewayPhase.FINISHED.name)
  ).use { it.moveToFirst() }

  /** A queued directory response or edit can target a DM. Its original invocation identifies the room. */
  fun isDirectoryReplyBlocked(sentAt: Long): Boolean = db.query(
    """SELECT 1 FROM outgoing o
       JOIN group_reply g ON g.invocation=o.invocation
       JOIN request r ON r.room=g.room AND r.aci=g.aci
       WHERE o.sent_at=? AND r.phase<>? LIMIT 1""",
    arrayOf(sentAt, GatewayPhase.FINISHED.name)
  ).use { it.moveToFirst() }

  fun intake(source: GatewayGroup, aci: String, generation: Long, defaults: GatewayDefaults, now: Long): GatewayRequest = transaction {
    val existing = db.query("SELECT * FROM request WHERE source=? AND aci=? AND generation=?", arrayOf(source.id, aci, generation))
      .use { if (it.moveToFirst()) readRequest(it) else null }
    if (existing != null) return@transaction existing

    val session = session(source.destination, aci)
    val number = nextReviewNumber(source.destination, aci, session)
    val data = GatewayRequest.initialData(source, defaults, now, number)
    val values = ContentValues().apply {
      put("source", source.id)
      put("room", source.destination)
      put("aci", aci)
      put("generation", generation)
      put("phase", GatewayPhase.INTAKE.name)
      put("version", 0)
      put("data", data.toString())
    }
    val id = db.insert("request", 0, values)
    writeSession(source.destination, aci, session.put("lastNumber", number))
    requireNotNull(request(id))
  }

  private fun nextReviewNumber(room: String, aci: String, session: JSONObject): Long {
    val highest = activeReviews(room, aci).maxOfOrNull { it.number } ?: return 1L
    return Math.addExact(maxOf(session.optLong("lastNumber"), highest), 1L)
  }

  fun intakeUnlessCleaning(source: GatewayGroup, aci: String, generation: Long, defaults: GatewayDefaults, now: Long): GatewayRequest? = transaction {
    if (session(source.destination, aci).optBoolean("cleaning")) null else intake(source, aci, generation, defaults, now)
  }

  /** Reopen only a ban-blocked review; use a fresh outgoing identity and current timers. */
  fun resumeAdmission(expected: GatewayRequest, source: GatewayGroup, defaults: GatewayDefaults, actor: String?, now: Long, commandAt: Long): GatewayRequest = transaction {
    val session = session(expected.room, expected.aci)
    require(!session.optBoolean("cleaning")) { "Gateway cleanup is in progress; try again." }
    val number = nextReviewNumber(expected.room, expected.aci, session)
    val data = GatewayRequest.initialData(source, defaults, now, number)
      .put("admissionActor", actor).put("admissionCommandAt", commandAt).put("screeningAttempt", expected.version + 1)
    require(expected.banBlocked) { "This review is not waiting for a Gateway ban override." }
    require(save(expected, expected.copy(phase = GatewayPhase.INTAKE, data = data))) { "The review changed; try again." }
    writeSession(expected.room, expected.aci, session.put("lastNumber", number))
    requireNotNull(request(expected.id))
  }

  /** False means another event won: callers must reload, never apply the stale action. */
  fun save(expected: GatewayRequest, updated: GatewayRequest): Boolean {
    require(expected.id == updated.id)
    val changed = db.update("request", 0, ContentValues().apply {
      put("phase", updated.phase.name); put("version", expected.version + 1); put("data", updated.data.toString())
    }, "id=? AND version=? AND phase=?", arrayOf(expected.id, expected.version, expected.phase.name)) == 1
    if (changed && expected.phase != updated.phase) Log.i("Gateway", "Review ${expected.id} (${expected.aci.take(8)}, source …${expected.source.takeLast(8)}): ${expected.phase} -> ${updated.phase}")
    return changed
  }

  fun finish(expected: GatewayRequest, reason: String): Boolean = expected.active && save(expected, expected.transition(GatewayPhase.FINISHED) {
    // Drop prompt/reply bookkeeping and timers. Retain only suppression and pending audit/cleanup.
    val audit = it.optLong("auditId", 0)
    val attempt = it.optLong("screeningAttempt")
    val keys = it.keys().asSequence().toList()
    keys.forEach(it::remove)
    it.put("reason", reason)
    if (audit != 0L) it.put("auditId", audit)
    if (attempt != 0L) it.put("screeningAttempt", attempt)
  })

  fun prune(request: GatewayRequest, nativeRequestGone: Boolean, outgoingComplete: Boolean, cleanupComplete: Boolean) {
    if (!request.active && nativeRequestGone && outgoingComplete && cleanupComplete) {
      transaction {
        if (db.delete("request", "id=? AND version=?", arrayOf(request.id, request.version)) == 1) {
          activeReviews(request.room, request.aci).firstOrNull()?.let {
            // A shared notification's idempotence key lives until the whole batch finishes.
            db.execSQL("UPDATE outgoing SET request_id=? WHERE request_id=? AND kind='administrator_notification'", arrayOf(it.id, request.id))
          }
          db.delete("outgoing", "request_id=?", arrayOf(request.id))
        }
      }
    }
  }

  fun setPaused(request: GatewayRequest, paused: Boolean, now: Long): Boolean {
    val since = request.data.optLong("pausedAt", 0)
    if ((since > 0) == paused) return false
    return save(request, request.transition { data ->
      if (paused) data.put("pausedAt", now) else {
        val duration = maxOf(0, now - since)
        listOf("promptAt", "admissionAt", "reviewAt").forEach { key -> if (data.has(key)) data.put(key, data.getLong(key) + duration) }
        if (!data.has("promptAt") && data.has("promptId")) {
          val confirmations = outgoingEvent(data.getLong("promptId")).map { confirmedAt(it.second) }
          if (confirmations.isNotEmpty() && confirmations.all { it != null }) {
            val acknowledged = confirmations.maxOf { it!! }
            val frozen = maxOf(0, now - maxOf(since, acknowledged))
            data.put("promptPauseMillis", data.optLong("promptPauseMillis") + frozen)
          }
        }
        data.remove("pausedAt")
      }
    })
  }

  fun satisfy(room: String, aci: String, messageId: Long, messageTime: Long, allowed: Set<Long>? = null, reviewAt: Long = messageTime): List<Long> = transaction {
    activeReviews(room, aci).filter {
      (allowed == null || it.id in allowed) && it.phase == GatewayPhase.WAITING_FOR_RESPONSE &&
        it.data.optLong("pausedAt", 0) == 0L && it.data.optLong("responseAfter", it.data.optLong("promptAt", Long.MAX_VALUE)) <= messageTime
    }.mapNotNull { request ->
      if (save(request, request.transition(GatewayPhase.WAITING_FOR_DECISION) { it.put("replyId", messageId).put("reviewAt", reviewAt); it.remove("deferredReplyId") })) request.id else null
    }
  }

  fun finishDeparture(room: String, aci: String, before: Long = Long.MAX_VALUE) = transaction {
    val session = session(room, aci)
    if (session.optBoolean("cleaning")) return@transaction
    val removing = session.optLong("removingRequest")
    activeReviews(room, aci).filter { it.data.optLong("created") <= before }.forEach {
      val reason = when {
        it.id == removing && it.phase == GatewayPhase.DENYING -> session.optString("removingOutcome", "denied")
        removing != 0L -> "gateway_departure_after_source_decision; source request unchanged"
        else -> "unplanned_gateway_departure"
      }
      finish(it, reason)
    }
    if (!hasActiveReview(room, aci)) saveSession(room, aci, session.put("owned", false).put("present", false))
  }

  fun claimCleanup(request: GatewayRequest): Boolean = transaction {
    if (request.active || hasActiveReview(request.room, request.aci)) return@transaction false
    val session = session(request.room, request.aci)
    if (!session.optBoolean("owned")) return@transaction false
    saveSession(request.room, request.aci, session.put("cleaning", true))
    true
  }

  fun session(room: String, aci: String): JSONObject = db.query("SELECT data FROM session WHERE room=? AND aci=?", arrayOf(room, aci)).use {
    if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
  }
  fun saveSession(room: String, aci: String, data: JSONObject) = transaction {
    // Membership work can carry an older session snapshot across a network call.
    // Only intake allocates numbers; such a snapshot must never roll back its counter.
    val latest = session(room, aci)
    val merged = JSONObject(data.toString())
    if (latest.has("lastNumber")) merged.put("lastNumber", latest.getLong("lastNumber")) else merged.remove("lastNumber")
    writeSession(room, aci, merged)
  }
  private fun writeSession(room: String, aci: String, data: JSONObject) {
    db.insert("session", 5, ContentValues().apply { put("room", room); put("aci", aci); put("data", data.toString()) })
  }
  fun removeSession(room: String, aci: String) = transaction {
    if (requests().none { it.room == room && it.aci == aci && it.active }) db.delete("session", "room=? AND aci=?", arrayOf(room, aci))
  }

  /** Acceptance can finish an interrupted command report, including invitations from older builds. */
  fun rememberBlocklistInvite(group: String, aci: String, report: BlocklistInvite) {
    db.insert("blocklist_invite", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, ContentValues().apply {
      put("group_id", group)
      put("aci", aci)
      put("announced", report.announced)
      put("listed", report.listed)
    })
  }

  fun takeBlocklistInvite(group: String, aci: String): BlocklistInvite? = transaction {
    val args = arrayOf(group, aci)
    val report = db.query("SELECT announced, listed FROM blocklist_invite WHERE group_id=? AND aci=?", args).use {
      if (it.moveToFirst()) BlocklistInvite(it.getInt(0) != 0, it.getInt(1) != 0) else null
    }
    if (report != null) db.delete("blocklist_invite", "group_id=? AND aci=?", args)
    report
  }

  /** Two public directory invocations shared by all senders in a room within the global rolling window. */
  fun reserveGroupReply(room: String, aci: String, invocation: Long, now: Long, cooldownMillis: Long, nextTimestamp: () -> Long): GroupReplyDelivery? = transaction {
    // Admission may have started while fetching links. Check before allocating either a public reply or a DM.
    if (hasActiveReview(room, aci)) return@transaction null
    clearExpired(now)
    val existing = db.query("SELECT room,aci,private_reply,response_at FROM group_reply WHERE invocation=?", arrayOf(invocation)).use {
      if (it.moveToFirst()) {
        require(it.getString(0) == room && it.getString(1) == aci) { "Group command identity changed." }
        GroupReplyDelivery(it.getInt(2) != 0, it.getLong(3))
      } else null
    }
    existing ?: run {
      val privately = cooldownMillis > 0 && db.query("SELECT COUNT(*) FROM group_reply WHERE room=? AND private_reply=0 AND created_at>?", arrayOf(room, now - cooldownMillis)).use {
        it.moveToFirst(); it.getInt(0) >= 2
      }
      val delivery = GroupReplyDelivery(privately, nextTimestamp())
      db.insert("group_reply", 0, ContentValues().apply {
        put("invocation", invocation); put("room", room); put("aci", aci); put("created_at", now)
        put("private_reply", if (delivery.privately) 1 else 0)
        put("response_at", delivery.responseAt)
        put("notice_at", 0L) // Required by schema v3. A reaction needs no outgoing message timestamp.
      })
      delivery
    }
  }

  /** A durable reservation prevents concurrent invocations from bypassing cooldowns. */
  fun reserveCooldown(key: String, invocation: Long, now: Long, duration: Long): Long = transaction {
    db.delete("cooldown", "until_at<=? AND consumed=1", arrayOf(now))
    // An abandoned invocation cannot leave a permanent reservation after its jobs expire.
    db.delete("cooldown", "until_at+86400000<=? AND consumed=0", arrayOf(now))
    val current = db.query("SELECT invocation,until_at FROM cooldown WHERE key=?", arrayOf(key)).use {
      if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
    }
    if (current != null && current.first != invocation) maxOf(1, current.second - now) else {
      if (duration > 0 && current == null) db.insert("cooldown", 0, ContentValues().apply {
        put("key", key); put("invocation", invocation); put("until_at", now + duration); put("duration", duration); put("consumed", 0)
      })
      0L
    }
  }
  fun consumeCooldown(invocation: Long, now: Long? = null) {
    if (now == null) db.execSQL("UPDATE cooldown SET consumed=1 WHERE invocation=?", arrayOf(invocation))
    else db.execSQL("UPDATE cooldown SET consumed=1,until_at=?+duration WHERE invocation=? AND consumed=0", arrayOf(now, invocation))
  }
  fun releaseCooldown(invocation: Long) { db.delete("cooldown", "invocation=? AND consumed=0", arrayOf(invocation)) }
  fun releaseIfIdle(invocation: Long) {
    val pending = db.query("SELECT 1 FROM outgoing WHERE invocation=? AND NOT (kind LIKE 'audience:%' AND confirmed_at=-1) LIMIT 1", arrayOf(invocation)).use { it.moveToFirst() }
    if (!pending) releaseCooldown(invocation)
  }

  /** Pending send metadata only. Successful/failed sends remove it after transport settles. */
  fun preserveContact(recipient: Long, sentAt: Long) {
    db.insert("private_send", 4, ContentValues().apply { put("recipient", recipient); put("sent_at", sentAt) })
  }
  fun preservesContact(recipient: Long, sentAt: Long): Boolean = db.query("SELECT 1 FROM private_send WHERE recipient=? AND sent_at=?", arrayOf(recipient, sentAt)).use { it.moveToFirst() }
  fun forgetPrivateSend(recipient: Long, sentAt: Long) { db.delete("private_send", "recipient=? AND sent_at=?", arrayOf(recipient, sentAt)) }

  fun outgoing(key: String): Pair<Long, Long>? = db.query("SELECT message_id,sent_at FROM outgoing WHERE key=?", arrayOf(key)).use {
    if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
  }
  fun reserveOutgoing(key: String, requestId: Long, kind: String, sentAt: Long, invocation: Long = 0) {
    db.insert("outgoing", 4, ContentValues().apply { put("key", key); put("request_id", requestId); put("kind", kind); put("sent_at", sentAt); put("message_id", 0); put("confirmed_at", 0); put("invocation", invocation) })
  }
  fun outgoingInserted(key: String, messageId: Long) { db.execSQL("UPDATE outgoing SET message_id=? WHERE key=?", arrayOf(messageId, key)) }
  fun pendingOutgoing(): List<Triple<String, Long, Long>> = db.query("SELECT key,message_id,sent_at FROM outgoing").use { cursor ->
    buildList { while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getLong(1), cursor.getLong(2))) }
  }

  fun questionPages(request: GatewayRequest): List<Long> = db.query(
    "SELECT message_id FROM outgoing WHERE request_id=? AND kind='spam' AND message_id>0 ORDER BY sent_at", arrayOf(request.id)
  ).use { cursor ->
    buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
  }.ifEmpty { listOf(request.data.getLong("promptId")) }

  fun compactFinished(request: GatewayRequest) = transaction {
    if (request.active || request(request.id)?.active != false) return@transaction
    activeReviews(request.room, request.aci).firstOrNull()?.let {
      db.execSQL("UPDATE outgoing SET request_id=? WHERE request_id=? AND kind='administrator_notification'", arrayOf(it.id, request.id))
    }
    db.delete("outgoing", "request_id=? AND confirmed_at>0", arrayOf(request.id))
    // Pending native sends can outlive this review. Preserve a cancellation
    // marker until transport consumes it, even after the request is pruned.
    db.execSQL("UPDATE outgoing SET request_id=0,kind='cancelled-review' WHERE request_id=? AND kind IN ('spam','spam_reminder','spam_resend','spam_auto_resend','administrator_notification','administrator_reminder','waiting_for_review','response_too_short')", arrayOf(request.id))
  }
  fun forgetOutgoing(key: String) { db.delete("outgoing", "key=?", arrayOf(key)) }
  fun outgoingRequest(sentAt: Long): Pair<Long, String>? = db.query("SELECT request_id,kind FROM outgoing WHERE sent_at=?", arrayOf(sentAt)).use {
    if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null
  }
  fun outgoingMessage(sentAt: Long): Long = db.query("SELECT message_id FROM outgoing WHERE sent_at=?", arrayOf(sentAt)).use { if (it.moveToFirst()) it.getLong(0) else 0 }
  fun bindRecipient(sentAt: Long, recipient: Long) { db.execSQL("UPDATE outgoing SET recipient=? WHERE sent_at=?", arrayOf(recipient, sentAt)) }
  // Keep transport restrictions separate from workflow kind/cancellation bookkeeping.
  // They survive review pruning so a manual resend cannot turn into a broadcast.
  fun setAudience(sentAt: Long, metadata: String) {
    db.insert("audience", 4, ContentValues().apply { put("sent_at", sentAt); put("metadata", metadata) })
  }
  fun audience(sentAt: Long): String = db.query("SELECT metadata FROM audience WHERE sent_at=?", arrayOf(sentAt)).use {
    if (it.moveToFirst()) it.getString(0) else outgoingRequest(sentAt)?.second?.takeIf { kind -> kind.startsWith(GatewayAudience.PREFIX) }.orEmpty()
  }
  fun audiences(): List<Long> = db.query("SELECT sent_at FROM audience").use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
  fun forgetAudience(sentAt: Long) { db.delete("audience", "sent_at=?", arrayOf(sentAt)) }
  fun bindMessage(sentAt: Long, messageId: Long) { db.execSQL("UPDATE outgoing SET message_id=? WHERE sent_at=?", arrayOf(messageId, sentAt)) }
  fun matchesOutgoing(sentAt: Long, recipient: Long, messageId: Long): Boolean = db.query("SELECT recipient,message_id FROM outgoing WHERE sent_at=?", arrayOf(sentAt)).use {
    it.moveToFirst() && (recipient == 0L || it.getLong(0) == 0L || it.getLong(0) == recipient) && (messageId == 0L || it.getLong(1) == 0L || it.getLong(1) == messageId)
  }
  fun outgoingEvent(messageId: Long): List<Triple<String, Long, Long>> {
    val all = pendingOutgoing()
    val prefix = all.firstOrNull { it.second == messageId }?.first?.substringBeforeLast(':') ?: return emptyList()
    return all.filter { it.first.substringBeforeLast(':') == prefix }.sortedBy { it.first.substringAfterLast(':').toIntOrNull() ?: 0 }
  }
  fun confirmedAt(messageId: Long): Long? = db.query("SELECT confirmed_at FROM outgoing WHERE message_id=?", arrayOf(messageId)).use {
    if (it.moveToFirst()) it.getLong(0).takeIf { time -> time > 0 } else null
  }
  fun recordAck(timestamp: Long, now: Long) { db.execSQL("UPDATE outgoing SET confirmed_at=? WHERE sent_at=? AND confirmed_at<=0", arrayOf(now, timestamp)) }
  fun markAudienceFailed(timestamp: Long) { db.execSQL("UPDATE outgoing SET confirmed_at=-1 WHERE sent_at=? AND confirmed_at<=0 AND kind LIKE 'audience:%'", arrayOf(timestamp)) }
  fun confirmOutgoing(timestamp: Long, now: Long): Long? = transaction {
    val record = db.query("SELECT request_id,invocation FROM outgoing WHERE sent_at=?", arrayOf(timestamp)).use {
      if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
    } ?: return@transaction null
    db.execSQL("UPDATE outgoing SET confirmed_at=? WHERE sent_at=? AND confirmed_at<=0", arrayOf(now, timestamp))
    if (record.second != 0L) consumeCooldown(record.second, now)
    if (record.first == 0L) db.delete("outgoing", "sent_at=? AND kind NOT LIKE 'audience:%'", arrayOf(timestamp))
    record.first.takeIf { it != 0L }
  }
  fun forgetTimestamp(timestamp: Long) {
    db.delete("outgoing", "sent_at=?", arrayOf(timestamp))
    db.delete("private_send", "sent_at=?", arrayOf(timestamp))
  }
  fun outgoingInvocation(timestamp: Long): Long = db.query("SELECT invocation FROM outgoing WHERE sent_at=?", arrayOf(timestamp)).use { if (it.moveToFirst()) it.getLong(0) else 0 }
  fun invocationSent(invocation: Long): Boolean = db.query("SELECT 1 FROM cooldown WHERE invocation=? AND consumed=1", arrayOf(invocation)).use { it.moveToFirst() }
  fun trackMediaDelete(id: Long) { db.insert("media_delete", 4, ContentValues().apply { put("message_id", id) }) }
  fun mediaDeleteTracked(id: Long): Boolean = db.query("SELECT 1 FROM media_delete WHERE message_id=?", arrayOf(id)).use { it.moveToFirst() }
  fun forgetMediaDelete(id: Long) { db.delete("media_delete", "message_id=?", arrayOf(id)) }
  fun claimScanRefresh(id: Long): Boolean = transaction {
    if (db.query("SELECT 1 FROM scan_refresh WHERE invocation=?", arrayOf(id)).use { it.moveToFirst() }) false else {
      db.insert("scan_refresh", 0, ContentValues().apply { put("invocation", id) })
      true
    }
  }
  fun finishScanRefresh(id: Long) { db.delete("scan_refresh", "invocation=?", arrayOf(id)) }
  fun clearExpired(now: Long) {
    db.delete("cooldown", "until_at<=? AND consumed=1 OR until_at+86400000<=? AND consumed=0", arrayOf(now, now))
    // Retain routing identities for the maximum configurable window (24 hours),
    // beyond the one-hour command/refresh job lifespan.
    db.delete("group_reply", "created_at<=?", arrayOf(now - 86_400_000L))
  }

  companion object {
    fun upgradeSchema(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
      require(oldVersion in 1..4 && newVersion in (oldVersion + 1)..5) { "Unsupported Gateway schema upgrade: $oldVersion -> $newVersion" }
      if (oldVersion < 2) createAudienceSchema(db)
      if (oldVersion < 3 && newVersion >= 3) createGroupReplySchema(db)
      if (oldVersion < 4 && newVersion >= 4) createBlocklistInviteSchema(db)
      if (newVersion >= 5) addBlocklistInviteResults(db)
    }
    private fun createBlocklistInviteSchema(db: SupportSQLiteDatabase) {
      db.execSQL("CREATE TABLE blocklist_invite(group_id TEXT NOT NULL, aci TEXT NOT NULL, PRIMARY KEY(group_id,aci))")
    }
    private fun addBlocklistInviteResults(db: SupportSQLiteDatabase) {
      db.execSQL("ALTER TABLE blocklist_invite ADD COLUMN announced INTEGER NOT NULL DEFAULT 0")
      db.execSQL("ALTER TABLE blocklist_invite ADD COLUMN listed INTEGER NOT NULL DEFAULT 0")
    }
    private fun createGroupReplySchema(db: SupportSQLiteDatabase) {
      db.execSQL("CREATE TABLE group_reply(invocation INTEGER PRIMARY KEY, room TEXT NOT NULL, aci TEXT NOT NULL, created_at INTEGER NOT NULL, private_reply INTEGER NOT NULL, response_at INTEGER NOT NULL, notice_at INTEGER NOT NULL)")
      db.execSQL("CREATE INDEX group_reply_window ON group_reply(room,aci,private_reply,created_at)")
    }
    private fun createAudienceSchema(db: SupportSQLiteDatabase) {
      db.execSQL("CREATE TABLE audience(sent_at INTEGER PRIMARY KEY, metadata TEXT NOT NULL)")
    }
    fun createSchema(db: SupportSQLiteDatabase) {
      db.execSQL("CREATE TABLE request(id INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT NOT NULL, room TEXT NOT NULL, aci TEXT NOT NULL, generation INTEGER NOT NULL, phase TEXT NOT NULL, version INTEGER NOT NULL, data TEXT NOT NULL, UNIQUE(source,aci,generation))")
      db.execSQL("CREATE INDEX request_room_aci ON request(room,aci,phase)")
      db.execSQL("CREATE TABLE session(room TEXT NOT NULL, aci TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(room,aci))")
      db.execSQL("CREATE TABLE cooldown(key TEXT PRIMARY KEY, invocation INTEGER NOT NULL, until_at INTEGER NOT NULL, duration INTEGER NOT NULL, consumed INTEGER NOT NULL)")
      db.execSQL("CREATE TABLE private_send(recipient INTEGER NOT NULL, sent_at INTEGER NOT NULL, PRIMARY KEY(recipient,sent_at))")
      db.execSQL("CREATE TABLE outgoing(key TEXT PRIMARY KEY, request_id INTEGER NOT NULL, kind TEXT NOT NULL, sent_at INTEGER NOT NULL UNIQUE, message_id INTEGER NOT NULL, confirmed_at INTEGER NOT NULL, invocation INTEGER NOT NULL, recipient INTEGER NOT NULL DEFAULT 0)")
      db.execSQL("CREATE TABLE media_delete(message_id INTEGER PRIMARY KEY)")
      db.execSQL("CREATE TABLE scan_refresh(invocation INTEGER PRIMARY KEY)")
      createAudienceSchema(db)
      createGroupReplySchema(db)
      createBlocklistInviteSchema(db)
      addBlocklistInviteResults(db)
    }
  }
}
