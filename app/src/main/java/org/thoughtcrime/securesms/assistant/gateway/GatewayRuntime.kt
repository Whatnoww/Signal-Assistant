/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import android.content.Context
import org.signal.core.util.Linkifier
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.jobs.GatewayIsolationDeleteJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayRequestPollJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.impl.RegisteredConstraint
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.MessageConstraintsUtil
import org.thoughtcrime.securesms.util.hasGiftBadge
import org.thoughtcrime.securesms.util.hasPoll
import org.thoughtcrime.securesms.util.hasSharedContact
import org.thoughtcrime.securesms.util.hasSticker

object GatewayRuntime {
  private val workSlots = java.util.concurrent.Semaphore(2)
  internal fun acquireWork(): Boolean = workSlots.tryAcquire()
  internal fun releaseWork() { workSlots.release() }
  private val pendingAssistantSends = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
  @Volatile private var observedConfiguration: GatewayConfiguration? = null
  @Volatile private var watchedGroups: Set<String>? = null
  @Volatile private var parsedConfiguration: Pair<String, GatewayConfiguration>? = null
  private data class Departure(val at: Long, val manual: Boolean)
  private val departures = java.util.concurrent.ConcurrentHashMap<String, Departure>()
  internal fun manualDeparture(room: String, aci: String) = departures["$room:$aci"]?.manual == true
  internal fun departureAt(room: String, aci: String) = departures["$room:$aci"]?.at ?: System.currentTimeMillis()

  /** Receive paths only consult this immutable routing snapshot, never XML or SQL. */
  fun observes(groupId: String): Boolean = watchedGroups?.contains(groupId) ?: true

  internal fun configurationAccepted(context: Context) {
    val current = configuration(context) ?: return
    if (current == observedConfiguration) return
    observedConfiguration = current
    val configuredGroups = current.groups.values.filter { it.enabled }.flatMap { listOf(it.id, it.destination) }.toSet()
    if (!current.configured && !context.getDatabasePath(GatewayDatabase.NAME).exists()) { watchedGroups = configuredGroups; return }
    // Already on an Assistant worker. Freeze at acceptance rather than the next deadline.
    val store = GatewayDatabase.get(context.applicationContext as Application)
    val requests = store.requests()
    watchedGroups = configuredGroups + requests.flatMap { listOf(it.source, it.room) }
    requests.forEach { request -> store.setPaused(request, current.groups[request.source]?.let { current.isPaused(it) || it.destination != request.room } ?: true, System.currentTimeMillis()) }
    GatewayRequestPollJob.schedule(current)
    GatewayWorkJob.recover()
  }
  internal fun paused(context: Context): Boolean = GitHubAutoReply.configurationDocument(context)?.let { document ->
    document.document.documentElement.direct("gateway")?.direct("paused")?.textContent?.trim() == "1"
  } ?: false

  internal fun configuration(context: Context, online: Boolean = false): GatewayConfiguration? {
    val snapshot = GitHubAutoReply.configurationSnapshot(context, online) ?: return null
    parsedConfiguration?.takeIf { it.first == snapshot.sha }?.let { return it.second }
    return GatewayConfiguration.parse(CommandDocument.parse(snapshot.xml)).also {
      parsedConfiguration = snapshot.sha to it
    }
  }

  @JvmStatic fun preservesContact(context: Context, recipientId: Long, timestamp: Long): Boolean {
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return false
    return try { GatewayDatabase.get(context.applicationContext as Application).preservesContact(recipientId, timestamp) } catch (e: Exception) {
      Log.w("Gateway", "Private-send tracking is unavailable (${e.javaClass.simpleName}); preserving profile-sharing state.")
      true
    }
  }

  internal fun prepareSend(context: Context, recipient: Recipient, timestamp: Long, invocation: Long, ownerRecovery: Boolean) {
    val configured = GitHubAutoReply.configurationDocument(context)?.document?.documentElement?.direct("gateway") != null
    if (!configured && !context.getDatabasePath(GatewayDatabase.NAME).exists()) return
    val store = GatewayDatabase.get(context.applicationContext as Application)
    if (store.outgoingRequest(timestamp) == null) store.reserveOutgoing("assistant:$timestamp", 0, if (ownerRecovery) "owner-recovery" else "command", timestamp, invocation)
    store.bindRecipient(timestamp, recipient.id.toLong())
    if (!recipient.isGroup) store.preserveContact(recipient.id.toLong(), timestamp)
    pendingAssistantSends += timestamp
  }

  /** Checked on native transport workers too: queued Assistant work cannot bypass a pause. */
  @JvmStatic fun maySend(context: Context, timestamp: Long, recipient: Long = 0, messageId: Long = 0): Boolean {
    return try { maySendTracked(context, timestamp, recipient, messageId) } catch (e: Exception) {
      Log.w("Gateway", "Queued-send tracking is unavailable (${e.javaClass.simpleName}).")
      // A separate Assistant storage failure must not fail ordinary Signal sends.
      timestamp !in pendingAssistantSends
    }
  }

  private fun maySendTracked(context: Context, timestamp: Long, recipient: Long, messageId: Long): Boolean {
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return true
    val store = GatewayDatabase.get(context.applicationContext as Application)
    if (!store.matchesOutgoing(timestamp, recipient, messageId)) return true
    val outgoing = store.outgoingRequest(timestamp) ?: return true
    if (outgoing.second == "owner-recovery") return true
    val config = configuration(context)
    val request = store.request(outgoing.first)
    val source = request?.let { config?.groups?.get(it.source) }
    val blockedDirectory = (outgoing.second == "groups" || outgoing.second == "command") && store.isDirectoryReplyBlocked(timestamp)
    val staleQuestion = when (outgoing.second) {
      "spam_auto_resend" -> true // Discard receipt-triggered repeats queued by earlier versions.
      "spam_resend" -> request == null || !GatewayQuestions(store, SignalGatewayPlatform(context, store)).maySend(request)
      else -> false
    }
    val stopped = blockedDirectory || staleQuestion || outgoing.second == "cancelled-review" || paused(context) || request != null && (source == null || config?.isPaused(source) == true || source.destination != request.room ||
      outgoing.second == "administrator_reminder" && request.phase != GatewayPhase.WAITING_FOR_DECISION ||
      (!request.active || request.data.optBoolean("departed")) && outgoing.second in setOf("spam", "spam_reminder", "administrator_notification", "administrator_reminder", "waiting_for_review", "response_too_short"))
    if (!stopped) return true
    store.transaction {
      val invocation = store.outgoingInvocation(timestamp)
      if (request != null) {
        when (outgoing.second) {
          "spam_resend", "spam_auto_resend" -> Unit
          "spam" -> if (request.phase == GatewayPhase.PROMPTING) store.save(request, request.transition(GatewayPhase.WAITING_FOR_MEMBERSHIP) { it.remove("promptId") })
          "spam_reminder" -> store.save(request, request.transition { it.remove("reminded") })
          "administrator_reminder" -> if (request.phase == GatewayPhase.WAITING_FOR_DECISION) store.save(request, request.transition { it.remove("adminReminded") })
          "administrator_notification" -> store.requests().filter { it.room == request.room && it.aci == request.aci && it.data.optLong("notificationId") == store.outgoingEvent(store.outgoingMessage(timestamp)).firstOrNull()?.second }
            .forEach { store.save(it, it.transition { data -> data.remove("notified"); data.remove("notificationId") }) }
          else -> if (request.data.has("auditId")) store.save(request, request.transition { it.remove("auditId") })
        }
      }
      store.forgetTimestamp(timestamp)
      store.releaseIfIdle(invocation)
    }
    // The failed-send callback can no longer match the deleted outgoing row.
    pendingAssistantSends -= timestamp
    return false
  }

  @JvmStatic fun acknowledged(context: Context, recipientId: Long, timestamp: Long, messageId: Long) {
    val now = System.currentTimeMillis()
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return
    try {
      val store = GatewayDatabase.get(context.applicationContext as Application)
      if (store.matchesOutgoing(timestamp, recipientId, messageId)) store.recordAck(timestamp, now)
    } catch (e: Exception) { Log.w("Gateway", "Native acknowledgement tracking deferred (${e.javaClass.simpleName}).") }
  }

  @JvmStatic fun sent(context: Context, recipientId: Long, timestamp: Long, messageId: Long = 0) {
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return
    try {
      val store = GatewayDatabase.get(context.applicationContext as Application)
      if (!store.matchesOutgoing(timestamp, recipientId, messageId)) return
      val requestId = store.transaction {
        val id = store.confirmOutgoing(timestamp, System.currentTimeMillis())
        store.forgetPrivateSend(recipientId, timestamp)
        id
      }
      pendingAssistantSends -= timestamp
      requestId?.let { id -> store.request(id)?.let { AppDependencies.jobManager.add(GatewayWorkJob(id, 0, it.room, urgent = true)) } }
    } catch (e: Exception) {
      // The native message is already sent. Tracking failure cannot retry it or
      // convert it to a failed Signal message; startup reconciles the receipt.
      Log.w("Gateway", "Send receipt tracking deferred (${e.javaClass.simpleName}).")
    }
  }

  @JvmStatic fun failed(context: Context, messageId: Long) {
    try { recordFailure(context, messageId) } catch (e: Exception) {
      Log.w("Gateway", "Failed-send tracking deferred (${e.javaClass.simpleName}).")
    }
  }

  private fun recordFailure(context: Context, messageId: Long) {
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return
    val store = GatewayDatabase.get(context.applicationContext as Application)
    if (!store.matchesOutgoing(message.dateSent, message.toRecipient.id.toLong(), message.id)) return
    val outgoing = store.outgoingRequest(message.dateSent) ?: return
    val invocation = store.outgoingInvocation(message.dateSent)
    store.forgetPrivateSend(message.toRecipient.id.toLong(), message.dateSent)
    if (outgoing.first == 0L) {
      if (!outgoing.second.startsWith(GatewayAudience.PREFIX)) store.forgetTimestamp(message.dateSent)
      else store.markAudienceFailed(message.dateSent)
      store.releaseIfIdle(invocation)
    }
    else store.request(outgoing.first)?.let { AppDependencies.jobManager.add(GatewayWorkJob(it.id, 0, it.room, urgent = true)) }
    pendingAssistantSends -= message.dateSent
  }

  internal fun releaseUnsentInvocation(context: Context, invocation: Long) {
    if (context.getDatabasePath(GatewayDatabase.NAME).exists()) GatewayDatabase.get(context.applicationContext as Application).releaseIfIdle(invocation)
  }

  internal fun mayDelete(context: Context, messageId: Long): Boolean {
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return true
    val store = GatewayDatabase.get(context.applicationContext as Application)
    if (!store.mediaDeleteTracked(messageId)) return true
    val config = configuration(context, true) ?: return false
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return false
    val room = SignalDatabase.threads.getRecipientForThreadId(message.threadId)?.groupId?.orElse(null)?.toString() ?: return false
    val aci = message.fromRecipient.aci.orElse(null)?.toString() ?: return false
    if (config.paused || config.groups[room]?.throttle == true || config.groups[room]?.deleteMedia != true) return false
    if (store.requests().none { it.active && it.room == room && it.aci == aci && config.groups[it.source]?.let { source -> !config.isPaused(source) } == true }) return false
    val state = SignalGatewayPlatform(context, store).activeGroup(room, true) ?: return false
    return state.botAdmin && MessageConstraintsUtil.isValidAdminDeleteSend(listOf(message), System.currentTimeMillis(), true)
  }

  internal fun deleteFinished(context: Context, messageId: Long) {
    try {
      if (context.getDatabasePath(GatewayDatabase.NAME).exists()) GatewayDatabase.get(context.applicationContext as Application).forgetMediaDelete(messageId)
    } catch (e: Exception) { Log.w("Gateway", "Media bookkeeping deferred (${e.javaClass.simpleName}).") }
  }

  @JvmStatic @JvmOverloads fun groupChanged(groupId: String, removed: List<String>, manual: List<String> = emptyList(), joined: List<String> = emptyList()) {
    if (!observes(groupId)) return
    val at = System.currentTimeMillis()
    joined.forEach { departures.remove("$groupId:$it") }
    removed.forEach { departures["$groupId:$it"] = Departure(at, it in manual) }
    departures.entries.removeIf { it.value.at < at - java.util.concurrent.TimeUnit.DAYS.toMillis(1) }
    AppDependencies.jobManager.add(GatewayWorkJob(groupId, removed, manual, at))
  }

  fun work(context: Context, requestId: Long, groupId: String, removed: List<String>, messageId: Long, intake: Boolean = false, manual: List<String> = emptyList(), eventAt: Long = System.currentTimeMillis()) {
    // Older persisted jobs can run without the registration constraint.
    if (!SignalStore.account.isPrimaryDevice || !RegisteredConstraint.isMet()) return
    val config = configuration(context, requestId == 0L && groupId.isBlank() && messageId == 0L)
    if (config?.configured != true && !context.getDatabasePath(GatewayDatabase.NAME).exists()) return
    val store = GatewayDatabase.get(context.applicationContext as Application)
    store.clearExpired(System.currentTimeMillis())
    if (requestId == 0L && groupId.isBlank() && messageId == 0L) {
      store.pendingOutgoing().forEach { (_, storedId, timestamp) ->
        pendingAssistantSends += timestamp
        val message = if (storedId != 0L) SignalDatabase.messages.getMessageRecordOrNull(storedId) else SignalDatabase.messages.getMessageFor(timestamp, Recipient.self().id)
        when {
          message == null && store.outgoingRequest(timestamp)?.first == 0L -> {
            val invocation = store.outgoingInvocation(timestamp)
            store.forgetTimestamp(timestamp); store.releaseIfIdle(invocation); pendingAssistantSends -= timestamp
          }
          message != null && message.isFailed -> failed(context, message.id)
          message != null && !message.isPending -> sent(context, message.toRecipient.id.toLong(), timestamp)
        }
      }
    }
    val platform = SignalGatewayPlatform(context, store)
    val engine = GatewayEngine(store, platform)
    // Capture departures durably even while paused; source actions still revalidate policy.
    if (eventAt > 0) removed.forEach { engine.departed(groupId, it, it in manual, eventAt) }
    if (config?.configured != true) {
      store.requests().filter { it.active }.forEach { store.setPaused(it, true, System.currentTimeMillis()) }
      return
    }
    if (requestId == 0L && groupId.isBlank() && messageId == 0L) GatewayRequestPollJob.schedule(config)
    watchedGroups = config.groups.values.filter { it.enabled }.flatMap { listOf(it.id, it.destination) }.toSet() + store.requests().flatMap { listOf(it.source, it.room) }
    if (intake) { engine.intake(groupId); return }
    if (requestId != 0L) {
      engine.step(requestId)
      return
    }
    if (messageId != 0L) {
      val message = SignalDatabase.messages.getMessageRecordOrNull(messageId)?.withAttachments() ?: return
      if (message.isOutgoing || message.isRemoteDelete || message.fromRecipient.isSelf || message.fromRecipient.isBlocked) return
      val recipient = SignalDatabase.threads.getRecipientForThreadId(message.threadId) ?: return
      val room = recipient.groupId.orElse(null)?.toString() ?: return
      val aci = message.fromRecipient.aci.orElse(null)?.toString() ?: return
      val active = store.requests().filter { it.room == room && it.aci == aci && it.active && config.groups[it.source]?.let { source -> !config.isPaused(source) } == true }
      if (config.paused || config.groups[room]?.throttle == true || active.isEmpty()) return
      val roomState = platform.activeGroup(room, false) ?: return
      if (store.session(room, aci).optBoolean("present") && aci !in roomState.members) {
        engine.departed(room, aci, manualDeparture(room, aci), departureAt(room, aci))
        active.forEach { platform.schedule(it.id, platform.now()) }
        return
      }
      val mms = message as? org.thoughtcrime.securesms.database.model.MmsMessageRecord
      // Link-preview thumbnails are stored separately from the message's slide deck.
      val media = mms?.linkPreviews?.isNotEmpty() == true || mms?.slideDeck?.slides?.any { !org.thoughtcrime.securesms.util.MediaUtil.isLongTextType(it.contentType) } == true
      val textMessage = !media && !message.isUpdate && !message.isPaymentNotification && !message.isPaymentTombstone &&
        !message.hasSharedContact() && !message.hasPoll() && !message.hasSticker() && !message.hasGiftBadge() && message.body.isNotBlank()
      // Use Signal's link detection on the applicant's own text, excluding quoted content.
      if (config.groups[room]?.deleteMedia == true && (media || (textMessage && Linkifier.findLinks(message.body).isNotEmpty()))) {
        if (platform.activeGroup(room, true)?.botAdmin == true && MessageConstraintsUtil.isValidAdminDeleteSend(listOf(message), platform.now(), true)) {
          AdminDeleteSendJob.create(message.id, emptyList())?.let { store.trackMediaDelete(message.id); AppDependencies.jobManager.add(it) }
        }
        return
      }
      GatewayIsolationDeleteJob.create(context, message.id)?.let(AppDependencies.jobManager::add)
      if (textMessage && !message.isEditMessage && message.body.trimStart().first() !in "!#") {
        // Compare local receive/send clocks, never applicant or server clock skew.
        engine.answer(room, aci, message.id, message.dateReceived, message.body)
      }
      return
    }
    if (groupId.isNotBlank()) {
      // A room-membership update is not a change to every source's join-request list.
      if (!config.paused) config.groups[groupId]?.takeIf { !config.isPaused(it) }?.let { AppDependencies.jobManager.add(GatewayWorkJob.intake(it.id)) }
      val affected = store.requests().filter { it.source == groupId || it.room == groupId }
      if (affected.isEmpty()) return
      val changed = platform.activeGroup(groupId, false) ?: return
      affected.forEach { request ->
        val waiting = request.phase == GatewayPhase.WAITING_FOR_RESPONSE || request.phase == GatewayPhase.WAITING_FOR_DECISION && request.data.optBoolean("notified")
        val sourceResolved = request.source == groupId && changed.requests[request.aci] != request.generation &&
          !(request.source == request.room && request.data.optBoolean("provisional") && request.aci in changed.members)
        val departed = request.room == groupId && store.session(request.room, request.aci).optBoolean("present") && request.aci !in changed.members
        if (!waiting || sourceResolved || departed) platform.schedule(request.id, platform.now())
      }
    } else {
      // Startup recovery: no periodic permission/blocklist polling.
      if (!config.paused) config.groups.values.filter { it.enabled }.forEach { AppDependencies.jobManager.add(GatewayWorkJob.intake(it.id)) }
      store.requests().forEach { platform.schedule(it.id, platform.now()) }
    }
  }
}
