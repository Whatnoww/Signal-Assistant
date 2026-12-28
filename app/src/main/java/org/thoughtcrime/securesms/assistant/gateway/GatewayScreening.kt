/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.json.JSONObject
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

/** Send the screening question and match an applicant's reply to the prompts already issued. */
internal class GatewayScreening(
  private val store: GatewayStore,
  private val platform: GatewayPlatform,
  private val review: GatewayReview
) {
  fun awaitMembership(
    request: GatewayRequest,
    room: GatewayGroupState,
    session: JSONObject,
    source: GatewayGroup,
    defaults: GatewayDefaults,
    now: Long
  ) {
    if (request.aci !in room.members) {
      if (now >= request.admissionDeadline) timeout(request, source)
      else platform.schedule(request.id, request.admissionDeadline)
      return
    }

    store.saveSession(request.room, request.aci, session.put("present", true))
    val promptId = platform.send(request, "prompt", "spam", mapOf("spamtext" to (source.spamText ?: defaults.spamText)))
    if (promptId != null) {
      store.save(request, request.transition(GatewayPhase.PROMPTING) { it.put("promptId", promptId) })
    }
    platform.schedule(request.id, now + 30_000)
  }

  fun confirmPrompt(request: GatewayRequest, now: Long) {
    val sent = platform.sendState(request.data.getLong("promptId"))
    if (sent.sentAt != null) {
      val waiting = request.transition(GatewayPhase.WAITING_FOR_RESPONSE) {
        it.put("promptAt", sent.sentAt + request.data.optLong("promptPauseMillis"))
        it.put("responseAfter", sent.responseAfter ?: sent.sentAt)
        it.remove("promptPauseMillis")
      }
      if (!store.save(request, waiting)) return
      request.data.optLong("deferredReplyId").takeIf { it != 0L }?.let(platform::replayAnswer)
      platform.schedule(request.id, waiting.responseReminderAt)
    } else if (sent.failed) {
      store.finish(request, "prompt_delivery_failed; source request unchanged")
      platform.schedule(request.id, now)
    } else {
      platform.schedule(request.id, now + 30_000)
    }
  }

  fun awaitResponse(request: GatewayRequest, source: GatewayGroup, defaults: GatewayDefaults, now: Long) {
    val expiresAt = request.responseDeadline
    if (now >= expiresAt) {
      timeout(request, source)
      return
    }

    val reminderAt = request.responseReminderAt
    if (now >= reminderAt && !request.data.optBoolean("reminded")) {
      platform.send(request, "reminder", "spam_reminder", mapOf("spamtext" to (source.spamText ?: defaults.spamText)), quoteId = request.data.getLong("promptId"))
      store.save(request, request.transition { it.put("reminded", true) })
    }
    platform.schedule(request.id, if (now < reminderAt) reminderAt else expiresAt)
  }

  private fun timeout(request: GatewayRequest, source: GatewayGroup) {
    if (source.admin) review.deny(request, "expired")
    else store.finish(request, "expired locally; source request pending; manual action required")
    platform.schedule(request.id, platform.now())
  }

  /** A fast answer may arrive before the send receipt or even before the PROMPTING commit. */
  fun deferReply(room: String, aci: String, messageId: Long, messageTime: Long, config: GatewayConfiguration) {
    for (request in store.activeReviews(room, aci)) {
      if (request.phase != GatewayPhase.PROMPTING && request.phase != GatewayPhase.WAITING_FOR_MEMBERSHIP) continue
      val source = config.groups[request.source] ?: continue
      if (config.isPaused(source)) continue
      val queued = platform.promptTimestamp(request) ?: continue
      if (queued <= messageTime) store.save(request, request.transition { it.put("deferredReplyId", messageId) })
    }
  }

  fun acceptReply(
    room: String,
    aci: String,
    messageId: Long,
    messageTime: Long,
    body: String,
    config: GatewayConfiguration
  ): List<GatewayRequest> {
    val eligible = store.activeReviews(room, aci).filter {
      it.phase == GatewayPhase.WAITING_FOR_RESPONSE && config.groups[it.source]?.let { source -> !config.isPaused(source) } == true
    }
    if (eligible.isEmpty()) return emptyList()

    val characters = responseCharacters(body)
    val timely = eligible.filter {
      it.data.optLong("pausedAt") == 0L && it.data.optLong("responseAfter", it.data.getLong("promptAt")) <= messageTime &&
        messageTime < it.responseDeadline
    }
    val (accepted, tooShort) = timely.partition { characters >= config.groups.getValue(it.source).minimumResponseChars(config.defaults) }
    tooShort.forEach { request ->
      remindShortReply(request, messageId, characters, config.groups.getValue(request.source), config.defaults)
    }

    val ids = store.satisfy(room, aci, messageId, messageTime, accepted.map { it.id }.toSet(), reviewAt = platform.now())
    return ids.mapNotNull(store::request)
  }

  private fun remindShortReply(request: GatewayRequest, messageId: Long, characters: Int, source: GatewayGroup, defaults: GatewayDefaults) {
    // Limit reminders per source without extending the original deadline.
    if (request.data.optLong("shortResponseId") == messageId) return
    if (request.data.has("shortResponseAt") && platform.now() - request.data.getLong("shortResponseAt") < 30_000) return
    val fields = mapOf(
      "spamtext" to (source.spamText ?: defaults.spamText),
      "min_response_chars" to source.minimumResponseChars(defaults).toString(),
      "response_chars" to characters.toString()
    )
    platform.send(request, "short-response:$messageId", "response_too_short", fields, quoteId = request.data.getLong("promptId"))
    store.save(request, request.transition { it.put("shortResponseId", messageId).put("shortResponseAt", platform.now()) })
  }

  companion object {
    /** Unicode code points, excluding whitespace, controls and invisible formatting. */
    internal fun responseCharacters(body: String): Int = body.codePoints().filter {
      !Character.isWhitespace(it) && !Character.isSpaceChar(it) && !Character.isISOControl(it) && Character.getType(it) != Character.FORMAT.toInt()
    }.count().toInt()
  }
}
