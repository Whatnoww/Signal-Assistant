/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

/** Notify reviewers and apply manual or automatic decisions after checking current permissions. */
internal class GatewayReview(private val store: GatewayStore, private val platform: GatewayPlatform) {
  fun notifyReviews(requests: List<GatewayRequest>, answerId: Long) {
    requests.forEach { platform.send(it, "waiting-for-review", "waiting_for_review", quoteId = answerId) }
    val notifications = platform.notify(requests, answerId)
    requests.forEach { request ->
      val notification = notifications[request.id] ?: return@forEach
      store.save(request, request.transition { it.put("notified", true).put("notificationId", notification) })
    }
  }

  fun awaitDecision(pending: GatewayRequest, source: GatewayGroup, defaults: GatewayDefaults, now: Long) {
    var request = initializeReviewTimer(pending, source, defaults) ?: return
    val expiresAt = request.reviewDeadline
    if (now >= expiresAt) {
      reviewTimeout(request, source)
      return
    }

    val reminderAt = request.reviewReminderAt
    // Save the next wake-up before sending so a delivery failure cannot strand a review.
    platform.schedule(request.id, if (now < reminderAt && !request.data.optBoolean("adminReminded")) reminderAt else expiresAt)
    if (!request.data.optBoolean("notified")) {
      notifyReviews(listOf(request), request.data.getLong("replyId"))
      request = store.request(request.id)?.takeIf { it.phase == GatewayPhase.WAITING_FOR_DECISION } ?: return
    }
    if (now >= reminderAt && !request.data.optBoolean("adminReminded")) {
      val remainingHours = (expiresAt - now + 3_599_999) / 3_600_000
      platform.send(request, "admin-reminder", "administrator_reminder",
        mapOf("remaining_hours" to remainingHours.toString()), quoteId = request.data.getLong("replyId"))
      store.save(request, request.transition { it.put("adminReminded", true) })
    }
  }

  fun resumeDecision(request: GatewayRequest, source: GatewayGroup) {
    if (request.phase == GatewayPhase.DENYING && request.data.optString("outcome") == "review_expired") {
      reviewTimeout(request, source)
      return
    }
    performDecision(
      request,
      approve = request.phase == GatewayPhase.APPROVING,
      actor = request.data.optString("actor").ifBlank { null },
      outcome = request.data.optString("outcome", "denied")
    )
  }

  fun deny(request: GatewayRequest, outcome: String) {
    performDecision(request, approve = false, actor = null, outcome = outcome)
  }

  private fun initializeReviewTimer(request: GatewayRequest, source: GatewayGroup, defaults: GatewayDefaults): GatewayRequest? {
    if (request.hasReviewTimers) return request
    // Reviews created before these timers existed get a full window on recovery.
    // Never infer their age from the prompt or deny a backlog immediately after upgrading.
    val initialized = request.transition {
      if (!it.has("reviewAt")) it.put("reviewAt", platform.now())
      if (!it.has("adminReminderMillis")) it.put("adminReminderMillis", source.adminReminderMillis(defaults))
      if (!it.has("autoDenyMillis")) it.put("autoDenyMillis", source.autoDenyMillis(defaults))
    }
    if (!store.save(request, initialized)) return null
    return store.request(request.id)?.takeIf { it.phase == GatewayPhase.WAITING_FOR_DECISION }
  }

  private fun reviewTimeout(request: GatewayRequest, source: GatewayGroup) {
    if (!source.admin) {
      if (store.finish(request, "review_expired; source request pending; manual action required")) platform.schedule(request.id, platform.now())
      return
    }
    val claimed = if (request.phase == GatewayPhase.WAITING_FOR_DECISION) {
      // Compete with a manual approval using the same version guard as other decisions.
      if (!store.save(request, request.transition(GatewayPhase.DENYING) { it.put("outcome", "review_expired") })) return
      store.request(request.id)?.takeIf { it.phase == GatewayPhase.DENYING && it.version == request.version + 1 } ?: return
    } else request
    // Permission loss or an interrupted native operation must not strand the denial
    // or create an immediate retry loop. Group changes can also retry sooner.
    platform.schedule(claimed.id, platform.now() + 15 * 60_000L)
    deny(claimed, "review_expired")
  }

  private fun performDecision(request: GatewayRequest, approve: Boolean, actor: String?, outcome: String) {
    val config = platform.configuration(true) ?: return
    val source = config.groups[request.source] ?: return
    if (config.isPaused(source) || source.destination != request.room) return
    val state = platform.group(request.source, true)
    if (actor != null && !source.canDecide(actor, state) { platform.group(request.room, true) }) {
      releaseDecision(request)
      return
    }
    if (!source.admin || !state.botAdmin) {
      platform.send(request, "permission-${request.version}", "permission_error")
      return
    }
    val blocked = approve && request.aci in (platform.blocklist() ?: return)
    val allow = approve && !blocked
    val finalOutcome = if (blocked) "ACI-Blocklist" else outcome
    val current = store.request(request.id) ?: return
    if (!current.active || current.version != request.version || current.phase != request.phase) return
    val provisional = request.isProvisionalMember(state)
    if (request.aci !in state.requests && !provisional) {
      store.finish(current, if (request.aci in state.members) "externally_approved" else "externally_resolved")
      platform.schedule(request.id, platform.now())
      return
    }

    val phase = if (allow) GatewayPhase.APPROVING else GatewayPhase.DENYING
    if (current.phase != phase && !store.save(current, current.transition(phase) { it.put("outcome", finalOutcome) })) return
    val claimed = store.request(request.id) ?: return
    val operation = when {
      allow && provisional -> null // A provisional member is already in the group.
      allow -> GatewayMutation.APPROVE
      provisional -> GatewayMutation.REMOVE
      else -> GatewayMutation.DENY
    }
    if (operation == GatewayMutation.REMOVE) {
      val session = store.session(request.room, request.aci)
      store.saveSession(request.room, request.aci, session.put("removingRequest", request.id).put("removingOutcome", finalOutcome))
    }
    if (operation != null) {
      try {
        platform.mutate(claimed, operation, actor)
      } catch (_: GatewayRoleChangedException) {
        if (operation == GatewayMutation.REMOVE) cancelRemoval(request)
        releaseDecision(claimed)
        return
      }
    }

    val latestState = platform.group(request.source, true)
    if (allow && request.aci !in latestState.members) return
    if (!allow && (request.aci in latestState.requests || (provisional && request.aci in latestState.members))) return
    if (allow && provisional && !recheckLocalApproval(request, actor, latestState)) return
    if (allow && request.source == request.room) {
      // Approval makes room membership permanent, even if separate source reviews remain.
      store.saveSession(request.room, request.aci, store.session(request.room, request.aci).put("owned", false))
    }
    store.request(request.id)?.let { store.finish(it, if (allow) "approved" else finalOutcome) }
    platform.schedule(request.id, platform.now())
  }

  /** Local approval has no native conflict guard. Check roles again after the blocklist lookup. */
  private fun recheckLocalApproval(request: GatewayRequest, actor: String?, state: GatewayGroupState): Boolean {
    val config = platform.configuration(false) ?: return false
    val source = config.groups[request.source] ?: return false
    if (config.isPaused(source) || source.destination != request.room || !state.botAdmin) return false
    if (actor == null || actor in state.admins) return true
    releaseDecision(request)
    return false
  }

  private fun cancelRemoval(request: GatewayRequest) {
    // A later departure must not be attributed to this cancelled decision.
    val session = store.session(request.room, request.aci)
    if (session.optLong("removingRequest") != request.id) return
    session.remove("removingRequest")
    session.remove("removingOutcome")
    store.saveSession(request.room, request.aci, session)
  }

  private fun releaseDecision(request: GatewayRequest) {
    val previous = GatewayPhase.entries.firstOrNull {
      it.name == request.data.optString("decisionFrom") && it !in setOf(GatewayPhase.APPROVING, GatewayPhase.DENYING, GatewayPhase.FINISHED)
    } ?: when {
      request.data.has("replyId") -> GatewayPhase.WAITING_FOR_DECISION
      request.data.has("promptAt") -> GatewayPhase.WAITING_FOR_RESPONSE
      request.data.has("promptId") -> GatewayPhase.PROMPTING
      request.data.has("admissionAt") -> GatewayPhase.WAITING_FOR_MEMBERSHIP
      else -> GatewayPhase.INTAKE
    }
    val restored = request.transition(previous) {
      it.remove("actor")
      it.remove("outcome")
      it.remove("decisionFrom")
    }
    if (store.save(request, restored)) platform.schedule(request.id, platform.now())
    platform.send(request, "permission-${request.version}", "permission_error")
  }
}
