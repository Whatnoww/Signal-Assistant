/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gateway

import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import java.util.concurrent.ConcurrentHashMap

/** Repeating a question never replaces the prompt or advances the review. */
internal class GatewayQuestions(private val store: GatewayStore, private val platform: SignalGatewayPlatform) {
  fun request(room: String, actor: String, command: MessageRecord, target: RecipientId?) {
    val applicant = if (target == null) actor else Recipient.resolved(target).aci.orElse(null)?.toString() ?: return
    val requests = store.requests().filter {
      it.room == room && it.aci == applicant && canRepeat(it, platform.now()) &&
        it.data.optLong("responseAfter", it.data.getLong("promptAt")) <= command.dateReceived
    }
    if (requests.isEmpty()) return
    val gateway = platform.activeGroup(room, fresh = target != null) ?: return
    if (!gateway.canPost || applicant !in gateway.members || actor !in gateway.members) return
    val requireSourceAdmin = target != null && actor !in gateway.admins
    for (request in requests) {
      val source = if (request.source == room) gateway else platform.activeGroup(request.source, fresh = requireSourceAdmin) ?: continue
      if (requireSourceAdmin && actor !in source.admins) continue
      if (!current(request, source)) continue
      val latest = SignalDatabase.messages.getMessageRecordOrNull(command.id) ?: return
      if (latest.isRemoteDelete || latest.isEditMessage || latest.body != command.body) return
      platform.resendQuestion(request, store.questionMessages(request).promptPages, command.id)
    }
  }

  private fun current(request: GatewayRequest, source: GatewayGroupState): Boolean {
    val config = platform.configuration(false) ?: return false
    val policy = config.groups[request.source] ?: return false
    if (config.isPaused(policy) || policy.destination != request.room) return false
    val latest = store.request(request.id) ?: return false
    if (!canRepeat(latest, platform.now()) || latest.data.getLong("promptId") != request.data.getLong("promptId")) return false
    return source.requests[request.aci] == request.generation ||
      request.source == request.room && request.data.optBoolean("provisional") && request.aci in source.members
  }

  /** Called after native send confirmation, on recovery and after a matching read receipt. */
  fun reconcile(id: Long) {
    watched.entries.removeIf { it.value.id == id }
    val request = store.request(id)?.takeIf { canRepeat(it, platform.now()) } ?: return
    val messages = store.questionMessages(request)
    if (messages.followUps.isEmpty() || messages.manuallyRepeated || messages.automaticPages >= messages.promptPages.size) return
    val applicant = Recipient.externalPush(ACI.parseOrThrow(request.aci)).id
    val prompt = SignalDatabase.messages.getMessageRecordOrNull(messages.promptPages.last()) ?: return
    val later = messages.followUps.filterKeys { it > prompt.dateSent }
    // Register before reading committed receipts so an early read or a restart cannot lose the event.
    val watch = Watch(id, request.room, applicant)
    later.keys.forEach { watched[it] = watch }
    if (!SignalStore.settings.isReadReceiptsEnabled || !unread(messages.promptPages, applicant)) {
      watched.entries.removeIf { it.value == watch }
      return
    }
    if (later.values.none { readBy(it, applicant) }) return
    val room = platform.activeGroup(request.room, false) ?: return
    val source = if (request.source == request.room) room else platform.activeGroup(request.source, false) ?: return
    if (room.canPost && request.aci in room.members && current(request, source)) {
      platform.resendQuestion(request, messages.promptPages, null)
    }
  }

  /** A departure, manual repeat or late read may race a queued group send. */
  fun maySend(request: GatewayRequest, automatic: Boolean): Boolean {
    if (!canRepeat(request, platform.now())) return false
    val room = platform.activeGroup(request.room, false) ?: return false
    if (!room.canPost || request.aci !in room.members) return false
    val source = if (request.source == request.room) room else platform.activeGroup(request.source, false) ?: return false
    if (!current(request, source)) return false
    if (!automatic) return true
    val messages = store.questionMessages(request)
    return SignalStore.settings.isReadReceiptsEnabled && !messages.manuallyRepeated &&
      unread(messages.promptPages, Recipient.externalPush(ACI.parseOrThrow(request.aci)).id)
  }

  companion object {
    private data class Watch(val id: Long, val room: String, val applicant: RecipientId)
    private val watched = ConcurrentHashMap<Long, Watch>()

    /** Receipt processing only consults the in-memory index. Give out-of-order receipts time to arrive. */
    fun readJobs(sender: RecipientId, timestamps: List<Long>): List<GatewayWorkJob> {
      if (watched.isEmpty()) return emptyList()
      return timestamps.mapNotNull { watched[it]?.takeIf { watch -> watch.applicant == sender } }
        .distinct().map { GatewayWorkJob.at(it.id, it.room, System.currentTimeMillis() + 10_000) }
    }

    private fun canRepeat(request: GatewayRequest, now: Long): Boolean {
      val data = request.data
      if (data.optLong("promptId") <= 0 || data.optLong("pausedAt") != 0L || data.optBoolean("departed")) return false
      return when (request.phase) {
        GatewayPhase.WAITING_FOR_RESPONSE -> now < data.optLong("promptAt") + data.optLong("removalMillis")
        GatewayPhase.WAITING_FOR_DECISION -> now < data.optLong("reviewAt") + data.optLong("autoDenyMillis")
        else -> false
      }
    }

    private fun status(messageId: Long, applicant: RecipientId) =
      SignalDatabase.groupReceipts.getGroupReceiptInfo(messageId).firstOrNull { it.recipientId == applicant }?.status

    private fun readBy(messageId: Long, applicant: RecipientId): Boolean = when (status(messageId, applicant)) {
      GroupReceiptTable.STATUS_READ, GroupReceiptTable.STATUS_VIEWED -> true
      else -> false
    }

    private fun unread(pages: List<Long>, applicant: RecipientId): Boolean = pages.all { promptId ->
      when (status(promptId, applicant)) {
        GroupReceiptTable.STATUS_DELIVERED, GroupReceiptTable.STATUS_UNDELIVERED ->
          SignalDatabase.reactions.getReactions(MessageId(promptId)).none { it.author == applicant }
        else -> false
      }
    }
  }
}
