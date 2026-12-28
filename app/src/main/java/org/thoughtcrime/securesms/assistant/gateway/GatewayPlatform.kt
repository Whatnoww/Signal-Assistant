/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration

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
