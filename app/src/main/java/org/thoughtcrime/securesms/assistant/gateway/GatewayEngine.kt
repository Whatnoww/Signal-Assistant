/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.json.JSONObject
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

/** Reconcile the current group state before advancing a persisted Gateway request. */
internal class GatewayEngine(private val store: GatewayStore, private val platform: GatewayPlatform) {
  private val review = GatewayReview(store, platform)
  private val screening = GatewayScreening(store, platform, review)

  fun intake(sourceId: String) {
    // Native events and the fallback poll already commit the discovered group state.
    // Intake only records work; membership mutations perform their own fresh checks.
    val config = platform.configuration(false) ?: return
    val source = config.groups[sourceId] ?: return
    if (config.isPaused(source)) return
    val state = platform.activeGroup(sourceId, false) ?: return
    state.requests.forEach { (aci, generation) ->
      if (store.session(source.destination, aci).optBoolean("cleaning")) return@forEach
      // A timestamp-less snapshot cannot prove a new generation after manual finish.
      val previous = store.firstFinishedRequest(sourceId, aci)
      if (previous != null && (generation == 0L || previous.generation == generation)) {
        if (previous.room == source.destination && previous.banBlocked) {
          platform.schedule(previous.id, platform.now())
        }
        return@forEach
      }
      val request = store.intakeUnlessCleaning(source, aci, generation, config.defaults, platform.now()) ?: return@forEach
      if (request.phase == GatewayPhase.INTAKE) platform.schedule(request.id, platform.now())
    }
  }

  fun step(id: Long) {
    val saved = store.request(id) ?: return
    val due = saved.deadlineDue(platform.now())
    val resumeBanned = saved.banBlocked
    val config = platform.configuration(saved.phase == GatewayPhase.INTAKE || due || resumeBanned) ?: return
    val source = config.groups[saved.source]
    if (source == null) {
      store.setPaused(saved, true, platform.now())
      return
    }

    val now = platform.now()
    val paused = config.isPaused(source) || source.destination != saved.room
    store.setPaused(saved, paused, now)
    var request = store.request(id) ?: return
    if (paused) return

    val refresh = request.phase == GatewayPhase.INTAKE || due || resumeBanned
    val refreshRoom = refresh || request.decisionInProgress
    val sameGroup = request.room == request.source
    val state = platform.activeGroup(request.source, if (sameGroup) refreshRoom else refresh) ?: return
    val room = if (sameGroup) state else platform.activeGroup(request.room, refreshRoom) ?: return
    if (resumeBanned && state.requests[request.aci] == request.generation && !store.session(request.room, request.aci).optBoolean("cleaning")) {
      request = store.resumeAdmission(request, source, config.defaults, null, now, now)
    }

    val session = store.session(request.room, request.aci)
    if (session.optBoolean("present") && request.aci !in room.members && !session.optBoolean("cleaning")) {
      departed(request.room, request.aci, platform.manualDeparture(request.room, request.aci), platform.departureAt(request.room, request.aci))
      request = store.request(id) ?: return
    }

    val reason = if (request.active) resolvedOutcome(request, source, state) else null
    if (reason != null) {
      store.finish(request, reason)
      platform.schedule(id, now)
      return
    }

    when (request.phase) {
      GatewayPhase.INTAKE -> beginAdmission(request, source, state, room, session, now)
      GatewayPhase.ADMITTING -> recoverAdmission(request, room, now)
      GatewayPhase.WAITING_FOR_MEMBERSHIP -> screening.awaitMembership(request, room, session, source, config.defaults, now)
      GatewayPhase.PROMPTING -> screening.confirmPrompt(request, now)
      GatewayPhase.WAITING_FOR_RESPONSE -> screening.awaitResponse(request, source, config.defaults, now)
      GatewayPhase.WAITING_FOR_DECISION -> review.awaitDecision(request, source, config.defaults, now)
      GatewayPhase.APPROVING, GatewayPhase.DENYING -> review.resumeDecision(request, source)
      GatewayPhase.FINISHED -> finishWork(request, state, room, config.groups[room.id]?.isolateUsers == true)
    }
  }

  private fun resolvedOutcome(request: GatewayRequest, source: GatewayGroup, state: GatewayGroupState): String? {
    if (request.data.optBoolean("departed") && !source.admin) {
      return "spam_test_failed_departure; source request pending; manual action required"
    }
    val generation = state.requests[request.aci]
    if (generation != null) return if (generation == request.generation) null else "cancelled_generation"
    if (request.isProvisionalMember(state)) return null

    val member = request.aci in state.members
    return when {
      request.phase == GatewayPhase.APPROVING && member -> "approved"
      request.phase == GatewayPhase.DENYING && !member -> request.data.optString("outcome", "denied")
      member -> "externally_approved"
      else -> "externally_resolved"
    }
  }

  private fun beginAdmission(
    request: GatewayRequest,
    source: GatewayGroup,
    state: GatewayGroupState,
    room: GatewayGroupState,
    session: JSONObject,
    now: Long
  ) {
    val blocklist = platform.blocklist() ?: return
    if (request.aci in blocklist) {
      if (source.admin) review.deny(request, "ACI-Blocklist")
      else store.finish(request, "ACI-Blocklist; source request pending; manual action required")
      platform.schedule(request.id, now)
      return
    }

    val admissionActor = request.data.optString("admissionActor").ifBlank { null }
    if (admissionActor != null && (admissionActor !in state.admins || admissionActor !in room.admins)) {
      platform.send(request, "admission-permission", "permission_error")
      return
    }
    if (!room.applicantsCanPost || !room.botAdmin || !room.canPost) return

    val alreadyPresent = request.aci in room.members || request.aci in room.invites
    if (!session.has("owned")) {
      store.saveSession(request.room, request.aci, session.put("owned", false).put("present", request.aci in room.members))
    }
    val updated = request.transition(GatewayPhase.ADMITTING) {
      it.put("admissionAt", now)
      if (request.source == request.room) it.put("provisional", true)
    }
    if (!store.save(request, updated)) return
    val admitting = store.request(request.id)?.takeIf { it.phase == GatewayPhase.ADMITTING && it.version == request.version + 1 } ?: return
    if (!alreadyPresent) {
      val operation = if (request.source == request.room) GatewayMutation.APPROVE else GatewayMutation.ADD
      val added = platform.mutate(admitting, operation, admissionActor)
      // Only a confirmed bot operation owns membership. A human may have added the applicant independently.
      if (added.added) {
        val latest = store.session(request.room, request.aci)
        store.saveSession(request.room, request.aci, latest.put("owned", true).put("present", added.member))
      }
    }

    // An administrator may have claimed a decision while native admission was running.
    if (!store.save(admitting, admitting.transition(GatewayPhase.WAITING_FOR_MEMBERSHIP))) return
    // Prompt confirmed members immediately, ahead of the backlog of other applicants.
    if (request.aci in platform.group(request.room, false).members) step(request.id)
    else platform.schedule(request.id, now)
  }

  private fun recoverAdmission(request: GatewayRequest, room: GatewayGroupState, now: Long) {
    // After a restart a missing member could have been removed manually. Never re-add or deny on that evidence.
    if (request.aci !in room.members && request.aci !in room.invites) {
      store.finish(request, "admission_outcome_unknown; source request unchanged")
    } else {
      store.save(request, request.transition(GatewayPhase.WAITING_FOR_MEMBERSHIP))
    }
    platform.schedule(request.id, now)
  }

  fun departed(room: String, aci: String, manual: Boolean = false, before: Long = Long.MAX_VALUE) {
    val session = store.session(room, aci)
    if (session.optBoolean("cleaning")) return
    if (store.activeReviews(room, aci).none { it.data.optLong("created") <= before }) return
    if (manual || session.optLong("removingRequest") != 0L) {
      store.finishDeparture(room, aci, before)
      return
    }

    store.transaction {
      store.activeReviews(room, aci).filter { it.data.optLong("created") <= before }.forEach { request ->
        store.save(request, request.transition(GatewayPhase.DENYING) {
          it.put("departed", true).put("outcome", "spam_test_failed_departure")
          it.remove("actor")
          it.remove("decisionFrom")
        })
      }
      if (store.activeReviews(room, aci).all { it.data.optBoolean("departed") }) {
        store.saveSession(room, aci, session.put("present", false).put("owned", false))
      }
    }
  }

  fun answer(room: String, aci: String, messageId: Long, messageTime: Long, body: String) {
    val config = platform.configuration(false) ?: return
    if (config.paused) return
    screening.deferReply(room, aci, messageId, messageTime, config)
    // Reconcile prompt confirmations before looking up the batch eligible for this answer.
    store.activeReviews(room, aci).filter { it.phase == GatewayPhase.PROMPTING }.forEach { step(it.id) }
    val accepted = screening.acceptReply(room, aci, messageId, messageTime, body, config)
    if (accepted.isEmpty()) return
    accepted.forEach { platform.schedule(it.id, platform.now()) }
    review.notifyReviews(accepted, messageId)
  }

  fun admit(room: String, reviewId: Long, actor: String, receivedAt: Long = platform.now()): GatewayRequest {
    val request = requireNotNull(store.request(reviewId)?.takeIf { it.room == room }) { "Use the review ID from a Gateway ban notice in this group." }
    val aci = request.aci
    val config = platform.configuration(true) ?: error("Configuration is not available.")
    val source = config.groups[request.source] ?: error("Source configuration is not available.")
    if (config.isPaused(source) || source.destination != request.room) throw GatewayPausedException()
    val state = platform.group(request.source, true)
    val gateway = platform.group(room, true)
    require(actor in state.admins && actor in gateway.admins) { "You must administer both ${source.name} and the Gateway group to override a Gateway ban." }
    require(state.active && gateway.active && gateway.botAdmin && gateway.canAdd && gateway.canPost && gateway.applicantsCanPost) { "Gateway admission permissions are unavailable." }
    require(request.source != request.room) { "For same-group screening, resolve the native join request manually." }
    require(state.requests[aci] == request.generation) { "The source join request changed; use its current Gateway review." }
    require(!store.session(room, aci).optBoolean("cleaning")) { "Gateway cleanup is in progress; try again." }
    val blocklist = platform.blocklist() ?: error("The ACI-Blocklist is unavailable; try again later.")
    require(aci !in blocklist) { "This user is on the ACI-Blocklist; a Gateway admission override is not allowed." }
    if (request.active) {
      require(request.data.has("admissionActor")) { "This review is already in progress." }
      require(request.data.optLong("admissionCommandAt") <= receivedAt) { "This command predates the resumed review." }
      if (request.phase == GatewayPhase.INTAKE && request.data.optString("admissionActor") != actor) {
        require(store.save(request, request.transition { it.put("admissionActor", actor) })) { "The review changed; try again." }
      }
    } else {
      store.resumeAdmission(request, source, config.defaults, actor, platform.now(), receivedAt)
    }
    platform.schedule(request.id, platform.now())
    return requireNotNull(store.request(request.id))
  }

  fun decide(room: String, aci: String, number: Long?, actor: String, approve: Boolean, receivedAt: Long = platform.now()): GatewayRequest {
    val request = requireNotNull(store.selectReview(room, aci, number)) { "Select the request using its displayed number." }
    require(request.data.optLong("created", Long.MAX_VALUE) <= receivedAt) { "This command predates the current review. Use its current Gateway request mapping." }
    val config = platform.configuration(true) ?: error("Configuration is not available.")
    val source = config.groups[request.source] ?: error("Source configuration is not available.")
    if (config.isPaused(source) || source.destination != request.room) throw GatewayPausedException()
    require(source.canDecide(actor, platform.group(request.source, true)) { platform.group(room, true) }) {
      if (source.allowsRoomDecisions) "Only source or Gateway room administrators can decide this request."
      else "You are not an administrator of ${source.name}."
    }
    require(source.admin) { "Source administrative actions are disabled; manual action is required." }
    if (request.decisionInProgress) {
      require((request.phase == GatewayPhase.APPROVING) == approve) { "A different decision is already in progress." }
      platform.schedule(request.id, platform.now())
      return request
    }
    val claimed = request.transition(if (approve) GatewayPhase.APPROVING else GatewayPhase.DENYING) {
      it.put("actor", actor).put("outcome", if (approve) "approved" else "denied").put("decisionFrom", request.phase.name)
    }
    require(store.save(request, claimed)) { "The request changed; try again." }
    platform.schedule(request.id, platform.now())
    return request
  }

  private fun finishWork(request: GatewayRequest, source: GatewayGroupState, room: GatewayGroupState, isolated: Boolean) {
    val reason = request.data.optString("reason", "finished")
    var auditId = request.data.optLong("auditId", 0)
    if (!request.data.has("auditId")) {
      // Remember an empty audience as a completed no-op. A later join must not revive this notice.
      auditId = platform.send(request, "outcome", "outcome", mapOf("confirmed_result" to reason)) ?: 0L
      if (!store.save(request, request.transition { it.put("auditId", auditId) })) return
    }
    val session = store.session(request.room, request.aci)
    val others = store.activeReviews(request.room, request.aci).any { it.id != request.id }
    val owned = session.optBoolean("owned")
    val needsCleanup = request.source != request.room && !others && owned && (request.aci in room.members || request.aci in room.invites)
    val complete = auditId == 0L || platform.sendState(auditId).let { it.sentAt != null || it.failed }
    if (needsCleanup) {
      // Transport rechecks room membership. Let a private outcome send or fail before removing its recipient.
      if (isolated && request.aci in room.members && !complete) {
        platform.schedule(request.id, platform.now() + 30_000)
        return
      }
      if (store.claimCleanup(request)) platform.mutate(request, GatewayMutation.CLEANUP)
      platform.schedule(request.id, platform.now())
      return
    }
    if (!others) {
      store.removeSession(request.room, request.aci)
      if (session.optBoolean("cleaning")) platform.cleaned(request.room)
    }
    if (complete) store.compactFinished(request)
    store.request(request.id)?.let { store.prune(it, source.requests[request.aci] != request.generation, complete, cleanupComplete = true) }
    if (!complete) platform.schedule(request.id, platform.now() + 30_000)
  }
}
