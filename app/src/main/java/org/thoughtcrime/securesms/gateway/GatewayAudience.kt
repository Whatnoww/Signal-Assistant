/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gateway

import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.github.AdminCommands
import org.thoughtcrime.securesms.github.GitHubAutoReply
import org.thoughtcrime.securesms.recipients.Recipient

/** Durable audience cap; an empty restricted audience must never become a broadcast. */
internal data class GatewayAudience(
  val acis: Set<String>,
  val scopes: Set<String>,
  val rootTimestamp: Long = 0,
  val reviews: Set<Long> = emptySet(),
  val blocklistSubject: String? = null
) {
  fun encode() = PREFIX + JSONObject().put("acis", JSONArray(acis.toList())).put("scopes", JSONArray(scopes.toList()))
    .put("root", rootTimestamp).put("reviews", JSONArray(reviews.toList())).put("blocklistSubject", blocklistSubject).toString()

  companion object {
    const val PREFIX = "audience:"
    private fun strings(json: JSONObject, key: String) = json.getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
    private fun decode(value: String) = JSONObject(value.removePrefix(PREFIX)).let {
      GatewayAudience(
        strings(it, "acis"), strings(it, "scopes"), it.optLong("root"),
        it.optJSONArray("reviews")?.let { a -> (0 until a.length()).map { i -> a.getLong(i) }.toSet() }.orEmpty(),
        it.optString("blocklistSubject").takeIf(String::isNotEmpty)
      )
    }
    private fun store(context: Context) = GatewayDatabase.get(context.applicationContext as Application)

    fun reserve(context: Context, audience: GatewayAudience, timestamp: Long, invocation: Long): String {
      val store = store(context)
      // Keep audience metadata only while its native message exists or is pending insertion.
      store.pendingOutgoing().filter { store.outgoingRequest(it.third)?.second?.startsWith(PREFIX) == true && it.second != 0L }
        .filter { SignalDatabase.messages.getMessageRecordOrNull(it.second) == null }.forEach { store.forgetTimestamp(it.third) }
      store.reserveOutgoing("audience:$timestamp", 0, audience.encode(), timestamp, invocation)
      store.audiences().filter { store.outgoingRequest(it) == null && SignalDatabase.messages.getMessageFor(it, Recipient.self().id) == null }.forEach(store::forgetAudience)
      store.setAudience(timestamp, audience.encode())
      return store.audience(timestamp)
    }

    @JvmStatic fun metadata(context: Context, messageId: Long): String {
      if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return ""
      val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return ""
      return store(context).audience(message.dateSent)
    }

    @JvmStatic @JvmOverloads fun prepareReceipts(context: Context, messageId: Long, metadata: String = metadata(context, messageId)) {
      if (metadata.isEmpty()) return
      val audience = decode(metadata)
      val ids = audience.acis.map { Recipient.externalPush(ACI.parseOrThrow(it)).id }
      SignalDatabase.groupReceipts.deleteRowsForMessage(messageId)
      if (ids.isNotEmpty()) SignalDatabase.groupReceipts.insert(ids, messageId, GroupReceiptTable.STATUS_UNDELIVERED, System.currentTimeMillis())
      val message = SignalDatabase.messages.getMessageRecord(messageId)
      store(context).bindMessage(message.dateSent, messageId)
    }

    @JvmStatic fun targets(context: Context, metadata: String, recipient: Recipient): Set<RecipientId> {
      val audience = decode(metadata)
      val config = GatewayRuntime.configuration(context) ?: return emptySet()
      if (config.paused) return emptySet()
      val platform = SignalGatewayPlatform(context, store(context))
      fun current(id: String) = try { platform.group(id, true) } catch (e: org.signal.core.util.groups.GroupChangeBusyException) {
        throw org.thoughtcrime.securesms.transport.RetryLaterException(e, 1000)
      }
      val state = try { current(recipient.requireGroupId().toString()) } catch (_: GatewayGroupUnavailableException) { return emptySet() }
      if (!state.active || !state.canPost) return emptySet()
      if (audience.scopes == setOf("blocklist-alert")) {
        val subject = audience.blocklistSubject ?: return emptySet()
        if (state.id == GroupTable.blocklistReportGroup() || subject !in state.members) return emptySet()
        return (audience.acis.intersect(state.members) - subject - Recipient.self().requireAci().toString())
          .map { Recipient.externalPush(ACI.parseOrThrow(it)).id }.toSet()
      }
      if (audience.scopes == setOf("mentioned")) {
        // The original recipient cap survives a later change to room isolation.
        return (audience.acis.intersect(state.members) - Recipient.self().requireAci().toString())
          .map { Recipient.externalPush(ACI.parseOrThrow(it)).id }.toSet()
      }
      if (audience.scopes == setOf("screening-review")) {
        if (config.groups[state.id]?.throttle == true) return emptySet()
        val reviews = audience.reviews.mapNotNull { store(context).request(it) }.filter {
          it.room == state.id && it.phase == GatewayPhase.WAITING_FOR_DECISION &&
            config.groups[it.source]?.let { source -> !config.isPaused(source) && source.destination == state.id } == true
        }
        val sources = reviews.map { config.groups.getValue(it.source) }.distinctBy { it.id }
        val sourceAdmins = sources.flatMap { current(it.id).admins }.toSet()
        // A queued summary can outlive a role or mode change. Room-only viewers
        // must still be eligible for every request named in the original message.
        val delegated = reviews.isNotEmpty() && reviews.size == audience.reviews.size && sources.all { it.allowsRoomDecisions }
        val admins = if (delegated) sourceAdmins + state.admins else sourceAdmins
        return (audience.acis.intersect(admins).intersect(state.members) - Recipient.self().requireAci().toString())
          .map { Recipient.externalPush(ACI.parseOrThrow(it)).id }.toSet()
      }
      val document = GitHubAutoReply.configurationDocument(context) ?: return emptySet()
      val enabled = GatewayController.adminReferenceScopes(document)
      val reviewers = if (audience.scopes.any { it.startsWith("review-") }) GatewayController.reviewAdmins(config, state, ::current) else emptySet()
      val blocklistAdmins = if ("blocklist-admin" in audience.scopes && "blocklist-admin" in enabled) BlocklistCommands.admins(platform, true) else emptySet()
      return audience.acis.filter { aci ->
        aci != Recipient.self().requireAci().toString() && aci in state.members && audience.scopes.isNotEmpty() && when {
          "owner" in audience.scopes -> AdminCommands.isAuthorized(BuildConfig.ADMIN_ACI, aci) && ("blocklist-admin" !in audience.scopes || aci in blocklistAdmins)
          audience.scopes == setOf("scan-admin") -> aci in state.admins
          audience.scopes == setOf("aci-admin") -> aci in state.admins && "group-aci" in enabled
          else -> GatewayController.groupHelpScopes(aci, state, config, enabled, reviewers, blocklistAdmins).containsAll(audience.scopes)
        }
      }.map { Recipient.externalPush(ACI.parseOrThrow(it)).id }.toSet()
    }

    @JvmStatic fun editTarget(metadata: String, fallback: Long): Long =
      if (metadata.isEmpty()) fallback else decode(metadata).rootTimestamp.takeIf { it > 0 } ?: fallback

    fun isolated(room: GatewayGroupState, mentions: List<Mention>, existing: GatewayAudience?): GatewayAudience {
      // Mentions in lookups, scans and blocklist alerts identify subjects. Keep their explicit audience.
      if (existing != null && existing.scopes != setOf("screening-review")) return existing
      val mentioned = mentions.mapNotNull { Recipient.resolved(it.recipientId).aci.orElse(null)?.toString() }.toSet()
      if (existing != null) {
        // Decision examples reference the applicant. Only explicit reviewer pings narrow a review.
        val addressed = existing.acis.intersect(mentioned)
        return if (addressed.isEmpty()) existing else existing.copy(acis = addressed)
      }
      val targets = mentioned.intersect(room.members) - Recipient.self().requireAci().toString()
      return GatewayAudience(targets, setOf("mentioned"))
    }

    fun scan(group: org.thoughtcrime.securesms.database.model.GroupRecord) = GatewayAudience(
      group.members.map(Recipient::resolved).filter { group.isAdmin(it) && !it.isSelf }.mapNotNull { it.aci.orElse(null)?.toString() }.toSet(), setOf("scan-admin")
    )
    fun forMessage(context: Context, messageId: Long): GatewayAudience? = metadata(context, messageId).takeIf { it.isNotEmpty() }?.let(::decode)
  }
}
