/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

internal data class GatewayGroupState(
  val id: String,
  val name: String,
  val members: Set<String>,
  val admins: Set<String>,
  val requests: Map<String, Long>,
  val invites: Set<String>,
  val banned: Set<String>,
  val active: Boolean,
  val canPost: Boolean,
  val botAdmin: Boolean,
  val canAdd: Boolean,
  val applicantsCanPost: Boolean = true
)

internal enum class GatewayMutation { ADD, APPROVE, DENY, REMOVE, CLEANUP }
internal class GatewayGroupUnavailableException : Exception("Group data is unavailable on this device.")
internal class GatewayRoleChangedException : IllegalArgumentException("The administrator's role changed.")
internal data class GatewayMutationResult(val added: Boolean = false, val member: Boolean = false)
internal data class GatewaySendState(val sentAt: Long? = null, val failed: Boolean = false, val responseAfter: Long? = sentAt)

/** Network and Signal effects are isolated from the transactional workflow for deterministic tests. */
internal interface GatewayPlatform {
  fun configuration(online: Boolean): GatewayConfiguration?
  fun groupOrNull(id: String, fresh: Boolean): GatewayGroupState?
  fun activeGroup(id: String, fresh: Boolean): GatewayGroupState? = groupOrNull(id, fresh)?.takeIf { it.active }
  // Operations that depend on membership must stop if it cannot be verified.
  fun group(id: String, fresh: Boolean): GatewayGroupState = groupOrNull(id, fresh) ?: throw GatewayGroupUnavailableException()
  fun blocklist(): Set<String>?
  fun mutate(request: GatewayRequest, operation: GatewayMutation, actor: String? = null): GatewayMutationResult
  /** No message is queued when an isolated reply has no remaining recipients. */
  fun send(request: GatewayRequest, key: String, template: String, fields: Map<String, String> = emptyMap(), quoteId: Long? = null): Long?
  fun sendState(messageId: Long): GatewaySendState
  /** Maps each notified review to its audience's outgoing message. */
  fun notify(requests: List<GatewayRequest>, messageId: Long): Map<Long, Long>
  fun schedule(id: Long, at: Long)
  fun now(): Long
  fun cleaned(room: String) {}
  fun promptTimestamp(request: GatewayRequest): Long? = null
  fun replayAnswer(messageId: Long) {}
  fun manualDeparture(room: String, aci: String): Boolean = false
  fun departureAt(room: String, aci: String): Long = now()
}

internal class GatewayEngine(private val store: GatewayStore, private val platform: GatewayPlatform) {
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
      val previous = store.requests().firstOrNull { it.source == sourceId && it.aci == aci && !it.active }
      if (previous != null && (generation == 0L || previous.generation == generation)) {
        if (previous.room == source.destination && previous.data.optString("reason") == "gateway_banned; source request unchanged") {
          platform.schedule(previous.id, platform.now())
        }
        return@forEach
      }
      val request = store.intakeUnlessCleaning(source, aci, generation, config.defaults, platform.now()) ?: return@forEach
      if (request.phase == GatewayPhase.INTAKE) platform.schedule(request.id, platform.now())
    }
  }

  fun step(id: Long) {
    var request = store.request(id) ?: return
    val due = deadlineDue(request, platform.now())
    val resumeBanned = !request.active && request.data.optString("reason") == "gateway_banned; source request unchanged"
    val config = platform.configuration(request.phase == GatewayPhase.INTAKE || due || resumeBanned) ?: return
    val source = config.groups[request.source] ?: run { store.setPaused(request, true, platform.now()); return }
    val now = platform.now()
    val paused = config.isPaused(source) || source.destination != request.room
    store.setPaused(request, paused, now)
    request = store.request(id) ?: return
    if (paused) return
    val decision = request.phase in setOf(GatewayPhase.APPROVING, GatewayPhase.DENYING)
    val refresh = request.phase == GatewayPhase.INTAKE || due || resumeBanned
    val state = platform.activeGroup(request.source, refresh || decision && request.source == request.room) ?: return
    val room = if (request.room == request.source) state else platform.activeGroup(request.room, refresh || decision) ?: return
    if (resumeBanned && state.requests[request.aci] == request.generation && !store.session(request.room, request.aci).optBoolean("cleaning")) {
      request = store.resumeAdmission(request, source, config.defaults, null, now, now)
    }

    val session = store.session(request.room, request.aci)
    if (session.optBoolean("present") && request.aci !in room.members && !session.optBoolean("cleaning")) {
      departed(request.room, request.aci, platform.manualDeparture(request.room, request.aci), platform.departureAt(request.room, request.aci))
      request = store.request(id) ?: return
    }
    if (!request.active) {
      finishWork(request, state, room, config.groups[room.id]?.isolateUsers == true)
      return
    }
    if (request.data.optBoolean("departed") && !source.admin) {
      store.finish(request, "spam_test_failed_departure; source request pending; manual action required")
      platform.schedule(id, now)
      return
    }

    val provisional = request.data.optBoolean("provisional")
    if (request.aci !in state.requests && !(request.source == request.room && provisional && request.aci in state.members)) {
      val reason = when {
        request.phase == GatewayPhase.APPROVING && request.aci in state.members -> "approved"
        request.phase == GatewayPhase.DENYING && request.aci !in state.members -> request.data.optString("outcome", "denied")
        request.aci in state.members -> "externally_approved"
        else -> "externally_resolved"
      }
      store.finish(request, reason)
      platform.schedule(id, now)
      return
    }
    if (request.aci in state.requests && request.generation != state.requests[request.aci]) {
      store.finish(request, "cancelled_generation")
      platform.schedule(id, now)
      return
    }

    when (request.phase) {
      GatewayPhase.INTAKE -> {
        val blocklist = platform.blocklist() ?: return
        if (request.aci in blocklist) {
          if (source.admin) performDecision(request, approve = false, actor = null, outcome = "ACI-Blocklist")
          else store.finish(request, "ACI-Blocklist; source request pending; manual action required")
          platform.schedule(id, now)
          return
        }
        val admissionActor = request.data.optString("admissionActor").ifBlank { null }
        if (admissionActor != null && (admissionActor !in state.admins || admissionActor !in room.admins)) {
          platform.send(request, "admission-permission", "permission_error")
          return
        }
        if (!room.applicantsCanPost || !room.botAdmin || !room.canPost) return
        val alreadyPresent = request.aci in room.members || request.aci in room.invites
        if (!session.has("owned")) store.saveSession(request.room, request.aci, session.put("owned", false).put("present", request.aci in room.members))
        val updated = request.transition(GatewayPhase.ADMITTING) {
          it.put("admissionAt", now)
          if (request.source == request.room) it.put("provisional", true)
        }
        if (!store.save(request, updated)) return
        val admitting = store.request(id)?.takeIf { it.phase == GatewayPhase.ADMITTING && it.version == request.version + 1 } ?: return
        if (!alreadyPresent) {
          val added = platform.mutate(admitting, if (request.source == request.room) GatewayMutation.APPROVE else GatewayMutation.ADD, admissionActor)
          // Only a confirmed bot operation owns membership. An interrupted/unknown
          // admission must never claim a member independently added by a human.
          if (added.added) store.saveSession(request.room, request.aci, store.session(request.room, request.aci).put("owned", true).put("present", added.member))
        }
        // An administrator may claim a decision while native admission is running.
        // Its newer state must survive completion of this earlier operation.
        if (store.save(admitting, admitting.transition(GatewayPhase.WAITING_FOR_MEMBERSHIP))) {
          // Confirmed membership can prompt immediately, without going to the end
          // of a room's backlog of other applicants and duplicate update jobs.
          if (request.aci in platform.group(request.room, false).members) step(id)
          else platform.schedule(id, now)
        }
      }
      GatewayPhase.ADMITTING -> {
        if (request.aci !in room.members && request.aci !in room.invites) {
          // A restart can leave no proof whether addition failed or a human
          // removed the member afterwards. Finish locally; do not turn that
          // uncertainty into a source denial or another admission attempt.
          store.finish(request, "admission_outcome_unknown; source request unchanged")
          platform.schedule(id, now)
          return
        }
        // An interrupted addition may have succeeded and then been manually undone.
        // Never blindly re-add. Wait for membership confirmation or admission timeout.
        store.save(request, request.transition(GatewayPhase.WAITING_FOR_MEMBERSHIP))
        platform.schedule(id, now)
      }
      GatewayPhase.WAITING_FOR_MEMBERSHIP -> {
        if (request.aci in room.members) {
          store.saveSession(request.room, request.aci, session.put("present", true))
          val promptId = platform.send(request, "prompt", "spam", mapOf("spamtext" to (source.spamText ?: config.defaults.spamText)))
          if (promptId == null) {
            platform.schedule(id, now + 30_000)
            return
          }
          store.save(request, request.transition(GatewayPhase.PROMPTING) { it.put("promptId", promptId) })
          platform.schedule(id, now + 30_000)
        } else if (now >= request.data.getLong("admissionAt") + request.data.getLong("admissionMillis")) {
          timeout(request, source)
        } else {
          platform.schedule(id, request.data.getLong("admissionAt") + request.data.getLong("admissionMillis"))
        }
      }
      GatewayPhase.PROMPTING -> {
        val sent = platform.sendState(request.data.getLong("promptId"))
        if (sent.sentAt != null) {
          val timerOrigin = sent.sentAt + request.data.optLong("promptPauseMillis")
          if (!store.save(request, request.transition(GatewayPhase.WAITING_FOR_RESPONSE) {
              it.put("promptAt", timerOrigin).put("responseAfter", sent.responseAfter ?: sent.sentAt); it.remove("promptPauseMillis")
            })) return
          request.data.optLong("deferredReplyId").takeIf { it != 0L }?.let(platform::replayAnswer)
          platform.schedule(id, timerOrigin + request.data.getLong("reminderMillis"))
        } else if (sent.failed) {
          store.finish(request, "prompt_delivery_failed; source request unchanged")
          platform.schedule(id, now)
        } else platform.schedule(id, now + 30_000)
      }
      GatewayPhase.WAITING_FOR_RESPONSE -> {
        val promptAt = request.data.getLong("promptAt")
        val expiresAt = promptAt + request.data.getLong("removalMillis")
        if (now >= expiresAt) timeout(request, source) else {
          val reminderAt = promptAt + request.data.getLong("reminderMillis")
          if (now >= reminderAt && !request.data.optBoolean("reminded")) {
            platform.send(request, "reminder", "spam_reminder", mapOf("spamtext" to (source.spamText ?: config.defaults.spamText)), quoteId = request.data.getLong("promptId"))
            store.save(request, request.transition { it.put("reminded", true) })
          }
          platform.schedule(id, if (now < reminderAt) reminderAt else expiresAt)
        }
      }
      GatewayPhase.WAITING_FOR_DECISION -> {
        request = initializeReviewTimer(request, source, config.defaults) ?: return
        val reviewAt = request.data.getLong("reviewAt")
        val expiresAt = reviewAt + request.data.getLong("autoDenyMillis")
        if (now >= expiresAt) {
          reviewTimeout(request, source)
          return
        }
        val reminderAt = reviewAt + request.data.getLong("adminReminderMillis")
        // Persist the next wake-up before sending, including when notification delivery fails.
        platform.schedule(id, if (now < reminderAt && !request.data.optBoolean("adminReminded")) reminderAt else expiresAt)
        if (!request.data.optBoolean("notified")) {
          notifyReviews(listOf(request), request.data.getLong("replyId"))
          request = store.request(id)?.takeIf { it.phase == GatewayPhase.WAITING_FOR_DECISION } ?: return
        }
        if (now >= reminderAt && !request.data.optBoolean("adminReminded")) {
          val remainingHours = (expiresAt - now + 3_599_999) / 3_600_000
          platform.send(request, "admin-reminder", "administrator_reminder",
            mapOf("remaining_hours" to remainingHours.toString()), quoteId = request.data.getLong("replyId"))
          store.save(request, request.transition { it.put("adminReminded", true) })
        }
      }
      GatewayPhase.APPROVING, GatewayPhase.DENYING -> {
        if (request.phase == GatewayPhase.DENYING && request.data.optString("outcome") == "review_expired") {
          reviewTimeout(request, source)
        } else performDecision(
          request, request.phase == GatewayPhase.APPROVING, request.data.optString("actor").ifBlank { null }, request.data.optString("outcome", "denied")
        )
      }
      GatewayPhase.FINISHED -> Unit
    }
  }

  private fun deadlineDue(request: GatewayRequest, now: Long): Boolean = when (request.phase) {
    GatewayPhase.WAITING_FOR_RESPONSE -> now >= request.data.getLong("promptAt") +
      request.data.getLong(if (request.data.optBoolean("reminded")) "removalMillis" else "reminderMillis")
    GatewayPhase.WAITING_FOR_DECISION -> request.data.has("reviewAt") && request.data.has("adminReminderMillis") && request.data.has("autoDenyMillis") &&
      now >= request.data.getLong("reviewAt") + request.data.getLong(if (request.data.optBoolean("adminReminded")) "autoDenyMillis" else "adminReminderMillis")
    GatewayPhase.WAITING_FOR_MEMBERSHIP -> request.data.has("admissionAt") &&
      now >= request.data.getLong("admissionAt") + request.data.getLong("admissionMillis")
    else -> false
  }

  fun departed(room: String, aci: String, manual: Boolean = false, before: Long = Long.MAX_VALUE) {
    val session = store.session(room, aci)
    if (session.optBoolean("cleaning")) return
    if (store.requests().none { it.room == room && it.aci == aci && it.active && it.data.optLong("created") <= before }) return
    if (manual || session.optLong("removingRequest") != 0L) {
      store.finishDeparture(room, aci, before)
    } else store.transaction {
      store.requests().filter { it.room == room && it.aci == aci && it.active && it.data.optLong("created") <= before }.forEach { request ->
        store.save(request, request.transition(GatewayPhase.DENYING) {
          it.put("departed", true).put("outcome", "spam_test_failed_departure")
          it.remove("actor"); it.remove("decisionFrom")
        })
      }
      if (store.requests().none { it.room == room && it.aci == aci && it.active && !it.data.optBoolean("departed") }) {
        store.saveSession(room, aci, session.put("present", false).put("owned", false))
      }
    }
  }

  fun answer(room: String, aci: String, messageId: Long, messageTime: Long, body: String) {
    val config = platform.configuration(false) ?: return
    if (config.paused) return
    // Save a reply that races the native send receipt or the PROMPTING commit.
    // Bind it only to already-issued prompts; future prompts cannot consume it.
    store.requests().filter { it.room == room && it.aci == aci && it.phase in setOf(GatewayPhase.PROMPTING, GatewayPhase.WAITING_FOR_MEMBERSHIP) &&
      config.groups[it.source]?.let { source -> !config.isPaused(source) } == true }.forEach { request ->
      val queued = platform.promptTimestamp(request)
      if (queued != null && queued <= messageTime) store.save(request, request.transition { it.put("deferredReplyId", messageId) })
    }
    // First reconcile prompt send confirmations so a fast reply cannot beat PROMPTING.
    store.requests().filter { it.room == room && it.aci == aci && it.phase == GatewayPhase.PROMPTING }.forEach { step(it.id) }
    val eligible = store.requests().filter { it.room == room && it.aci == aci && it.phase == GatewayPhase.WAITING_FOR_RESPONSE &&
      config.groups[it.source]?.let { source -> !config.isPaused(source) } == true }
    if (eligible.isEmpty()) return
    val characters = responseCharacters(body)
    val timely = eligible.filter {
      it.data.optLong("pausedAt") == 0L && it.data.optLong("responseAfter", it.data.getLong("promptAt")) <= messageTime &&
        messageTime < it.data.getLong("promptAt") + it.data.getLong("removalMillis")
    }
    val (accepted, tooShort) = timely.partition { characters >= config.groups.getValue(it.source).minimumResponseChars(config.defaults) }
    tooShort.forEach { request ->
      // One reminder per message, at most once every 30 seconds per source.
      // Keep the original screening deadline; retries cannot extend it.
      val previous = request.data.optLong("shortResponseId")
      if (previous == messageId || request.data.has("shortResponseAt") && platform.now() - request.data.getLong("shortResponseAt") < 30_000) return@forEach
      val source = config.groups.getValue(request.source)
      platform.send(request, "short-response:$messageId", "response_too_short", mapOf(
        "spamtext" to (source.spamText ?: config.defaults.spamText),
        "min_response_chars" to source.minimumResponseChars(config.defaults).toString(),
        "response_chars" to characters.toString()
      ), quoteId = request.data.getLong("promptId"))
      store.save(request, request.transition { it.put("shortResponseId", messageId).put("shortResponseAt", platform.now()) })
    }
    val ids = store.satisfy(room, aci, messageId, messageTime, accepted.map { it.id }.toSet(), reviewAt = platform.now())
    val requests = ids.mapNotNull(store::request)
    if (requests.isNotEmpty()) {
      requests.forEach { platform.schedule(it.id, platform.now()) }
      notifyReviews(requests, messageId)
    }
  }

  private fun notifyReviews(requests: List<GatewayRequest>, answerId: Long) {
    requests.forEach { platform.send(it, "waiting-for-review", "waiting_for_review", quoteId = answerId) }
    val notifications = platform.notify(requests, answerId)
    requests.forEach { request ->
      val notification = notifications[request.id] ?: return@forEach
      store.save(request, request.transition { it.put("notified", true).put("notificationId", notification) })
    }
  }

  companion object {
    /** Unicode code points, excluding whitespace, controls and invisible formatting. */
    internal fun responseCharacters(body: String): Int = body.codePoints().filter {
      !Character.isWhitespace(it) && !Character.isSpaceChar(it) && !Character.isISOControl(it) && Character.getType(it) != Character.FORMAT.toInt()
    }.count().toInt()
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
    val unresolved = store.requests().filter { it.room == room && it.aci == aci && it.active }
    val request = if (number == null) unresolved.singleOrNull() else unresolved.firstOrNull { it.number == number }
    requireNotNull(request) { "Select the request using its displayed number." }
    require(request.data.optLong("created", Long.MAX_VALUE) <= receivedAt) { "This command predates the current review. Use its current Gateway request mapping." }
    val config = platform.configuration(true) ?: error("Configuration is not available.")
    val source = config.groups[request.source] ?: error("Source configuration is not available.")
    if (config.isPaused(source) || source.destination != request.room) throw GatewayPausedException()
    require(source.canDecide(actor, platform.group(request.source, true)) { platform.group(room, true) }) {
      if (source.allowsRoomDecisions) "Only source or Gateway room administrators can decide this request."
      else "You are not an administrator of ${source.name}."
    }
    require(source.admin) { "Source administrative actions are disabled; manual action is required." }
    if (request.phase in setOf(GatewayPhase.APPROVING, GatewayPhase.DENYING)) {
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

  private fun performDecision(request: GatewayRequest, approve: Boolean, actor: String?, outcome: String) {
    val config = platform.configuration(true) ?: return
    val source = config.groups[request.source] ?: return
    if (config.isPaused(source) || source.destination != request.room) return
    val state = platform.group(request.source, true)
    if (actor != null && !source.canDecide(actor, state) { platform.group(request.room, true) }) {
      releaseDecision(request)
      platform.send(request, "permission-${request.version}", "permission_error")
      return
    }
    if (!source.admin || !state.botAdmin) {
      platform.send(request, "permission-${request.version}", "permission_error")
      return
    }
    val checked = if (approve) platform.blocklist() ?: return else null
    val blocked = checked?.contains(request.aci) == true
    val allow = approve && !blocked
    val finalOutcome = if (blocked) "ACI-Blocklist" else outcome
    val current = store.request(request.id) ?: return
    if (!current.active || current.version != request.version || current.phase != request.phase) return
    val pending = request.aci in state.requests
    val provisional = request.source == request.room && request.data.optBoolean("provisional") && request.aci in state.members
    if (pending || provisional) {
      val phase = if (allow) GatewayPhase.APPROVING else GatewayPhase.DENYING
      if (current.phase != phase && !store.save(current, current.transition(phase) { it.put("outcome", finalOutcome) })) return
      val claimed = store.request(request.id) ?: return
      if (!allow && provisional) store.saveSession(request.room, request.aci, store.session(request.room, request.aci)
        .put("removingRequest", request.id).put("removingOutcome", finalOutcome))
      if (!(allow && provisional)) {
        val operation = if (allow) GatewayMutation.APPROVE else if (provisional) GatewayMutation.REMOVE else GatewayMutation.DENY
        try {
          platform.mutate(claimed, operation, actor)
        } catch (_: GatewayRoleChangedException) {
          if (operation == GatewayMutation.REMOVE) {
            // The guard stopped the removal. A later departure must not be
            // attributed to this cancelled decision.
            val session = store.session(request.room, request.aci)
            if (session.optLong("removingRequest") == request.id) {
              session.remove("removingRequest")
              session.remove("removingOutcome")
              store.saveSession(request.room, request.aci, session)
            }
          }
          releaseDecision(claimed)
          platform.send(claimed, "permission-${claimed.version}", "permission_error")
          return
        }
      }
      val latestState = platform.group(request.source, true)
      if (allow && request.aci !in latestState.members) return
      if (!allow && (request.aci in latestState.requests || (provisional && request.aci in latestState.members))) return
      if (allow && provisional) {
        // Local same-group approval has no native patch/conflict guard, so
        // revalidate after the potentially slow blocklist check as well.
        val latestConfig = platform.configuration(false) ?: return
        val latestPolicy = latestConfig.groups[request.source] ?: return
        if (latestConfig.isPaused(latestPolicy) || latestPolicy.destination != request.room || !latestState.botAdmin) return
        if (actor != null && actor !in latestState.admins) {
          releaseDecision(request)
          platform.send(request, "permission-${request.version}", "permission_error")
          return
        }
      }
      if (allow && request.source == request.room) {
        // Approval makes room membership permanent, even if separate source reviews remain.
        store.saveSession(request.room, request.aci, store.session(request.room, request.aci).put("owned", false))
      }
      store.request(request.id)?.let { store.finish(it, if (allow) "approved" else finalOutcome) }
    } else store.finish(current, if (request.aci in state.members) "externally_approved" else "externally_resolved")
    platform.schedule(request.id, platform.now())
  }

  private fun releaseDecision(request: GatewayRequest) {
    val previous = GatewayPhase.entries.firstOrNull { it.name == request.data.optString("decisionFrom") && it !in setOf(GatewayPhase.APPROVING, GatewayPhase.DENYING, GatewayPhase.FINISHED) }
      ?: when {
        request.data.has("replyId") -> GatewayPhase.WAITING_FOR_DECISION
        request.data.has("promptAt") -> GatewayPhase.WAITING_FOR_RESPONSE
        request.data.has("promptId") -> GatewayPhase.PROMPTING
        request.data.has("admissionAt") -> GatewayPhase.WAITING_FOR_MEMBERSHIP
        else -> GatewayPhase.INTAKE
      }
    if (store.save(request, request.transition(previous) { it.remove("actor"); it.remove("outcome"); it.remove("decisionFrom") })) {
      platform.schedule(request.id, platform.now())
    }
  }

  private fun initializeReviewTimer(request: GatewayRequest, source: GatewayGroup, defaults: GatewayDefaults): GatewayRequest? {
    if (request.data.has("reviewAt") && request.data.has("adminReminderMillis") && request.data.has("autoDenyMillis")) return request
    // Reviews created before these timers existed get a full window on recovery.
    // Never infer their age from the prompt or deny a backlog immediately after upgrading.
    if (!store.save(request, request.transition {
        if (!it.has("reviewAt")) it.put("reviewAt", platform.now())
        if (!it.has("adminReminderMillis")) it.put("adminReminderMillis", source.adminReminderMillis(defaults))
        if (!it.has("autoDenyMillis")) it.put("autoDenyMillis", source.autoDenyMillis(defaults))
      })) return null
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
    performDecision(claimed, false, null, "review_expired")
  }

  private fun timeout(request: GatewayRequest, source: GatewayGroup) {
    if (source.admin) performDecision(request, false, null, "expired")
    else store.finish(request, "expired locally; source request pending; manual action required")
    platform.schedule(request.id, platform.now())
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
    val others = store.requests().any { it.id != request.id && it.room == request.room && it.aci == request.aci && it.active }
    val owned = session.optBoolean("owned")
    val needsCleanup = request.source != request.room && !others && owned && (request.aci in room.members || request.aci in room.invites)
    val complete = auditId == 0L || platform.sendState(auditId).let { it.sentAt != null || it.failed }
    if (needsCleanup) {
      // Transport rechecks room membership. Let a private outcome send or fail before removing its recipient.
      if (isolated && request.aci in room.members && !complete) {
        platform.schedule(request.id, platform.now() + 30_000)
        return
      }
      if (!store.claimCleanup(request)) { platform.schedule(request.id, platform.now()); return }
      platform.mutate(request, GatewayMutation.CLEANUP)
      platform.schedule(request.id, platform.now())
      return
    }
    if (!others && !needsCleanup) {
      store.removeSession(request.room, request.aci)
      if (session.optBoolean("cleaning")) platform.cleaned(request.room)
    }
    if (complete) store.compactFinished(request)
    store.request(request.id)?.let { store.prune(it, source.requests[request.aci] != request.generation, complete, !needsCleanup) }
    if (!complete) platform.schedule(request.id, platform.now() + 30_000)
  }
}
