/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.json.JSONObject
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup

/** Phase names are persisted in the Gateway database. */
internal enum class GatewayPhase {
  INTAKE,
  ADMITTING,
  WAITING_FOR_MEMBERSHIP,
  PROMPTING,
  WAITING_FOR_RESPONSE,
  WAITING_FOR_DECISION,
  APPROVING,
  DENYING,
  FINISHED
}

internal data class GatewayRequest(
  val id: Long,
  val source: String,
  val room: String,
  val aci: String,
  val generation: Long,
  val phase: GatewayPhase,
  val version: Long,
  val data: JSONObject
) {
  val active: Boolean get() = phase != GatewayPhase.FINISHED
  val decisionInProgress: Boolean get() = phase == GatewayPhase.APPROVING || phase == GatewayPhase.DENYING
  val banBlocked: Boolean get() = !active && data.optString("reason") == BAN_BLOCKED_REASON

  // Existing active reviews retain the number already posted before this field existed.
  val number: Long get() = data.optLong("number", id)

  fun isProvisionalMember(state: GatewayGroupState): Boolean =
    source == room && data.optBoolean("provisional") && aci in state.members

  // Read deadlines from the durations saved with this request. A pause shifts the start times.
  val admissionDeadline: Long get() = data.getLong("admissionAt") + data.getLong("admissionMillis")
  val responseReminderAt: Long get() = data.getLong("promptAt") + data.getLong("reminderMillis")
  val responseDeadline: Long get() = data.getLong("promptAt") + data.getLong("removalMillis")
  val reviewReminderAt: Long get() = data.getLong("reviewAt") + data.getLong("adminReminderMillis")
  val reviewDeadline: Long get() = data.getLong("reviewAt") + data.getLong("autoDenyMillis")
  val hasReviewTimers: Boolean get() = data.has("reviewAt") && data.has("adminReminderMillis") && data.has("autoDenyMillis")

  /** Refresh native state before a due action. Older reviews acquire their timers on recovery. */
  fun deadlineDue(now: Long): Boolean = when (phase) {
    GatewayPhase.WAITING_FOR_MEMBERSHIP -> data.has("admissionAt") && now >= admissionDeadline
    GatewayPhase.WAITING_FOR_RESPONSE -> now >= (if (data.optBoolean("reminded")) responseDeadline else responseReminderAt)
    GatewayPhase.WAITING_FOR_DECISION -> hasReviewTimers && now >= (if (data.optBoolean("adminReminded")) reviewDeadline else reviewReminderAt)
    else -> false
  }

  fun transition(phase: GatewayPhase = this.phase, edit: (JSONObject) -> Unit = {}): GatewayRequest =
    copy(phase = phase, data = JSONObject(data.toString()).also(edit))

  companion object {
    const val BAN_BLOCKED_REASON = "gateway_banned; source request unchanged"

    fun initialData(source: GatewayGroup, defaults: GatewayDefaults, now: Long, number: Long): JSONObject = JSONObject()
      .put("created", now)
      .put("admissionMillis", source.admissionMillis(defaults))
      .put("reminderMillis", source.reminderMillis(defaults))
      .put("removalMillis", source.removalMillis(defaults))
      .put("adminReminderMillis", source.adminReminderMillis(defaults))
      .put("autoDenyMillis", source.autoDenyMillis(defaults))
      .put("number", number)
  }
}
