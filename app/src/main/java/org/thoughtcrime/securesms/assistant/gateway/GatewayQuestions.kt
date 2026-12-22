/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.recipients.Recipient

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
      platform.resendQuestion(request, command.id)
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

  /** A queued manual repeat can outlive the review or the applicant's membership. */
  fun maySend(request: GatewayRequest): Boolean {
    if (!canRepeat(request, platform.now())) return false
    val room = platform.activeGroup(request.room, false) ?: return false
    if (!room.canPost || request.aci !in room.members) return false
    val source = if (request.source == request.room) room else platform.activeGroup(request.source, false) ?: return false
    return current(request, source)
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
}
