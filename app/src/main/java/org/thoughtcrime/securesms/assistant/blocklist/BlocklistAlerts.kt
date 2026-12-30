/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.logging.Log
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.gateway.BlocklistInvite
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

internal object BlocklistAlerts {
  private val TAG = Log.tag(BlocklistAlerts::class)

  /** Run in order on the reporting executor, after each membership update commits. */
  fun acceptedInvites(context: Context, groupId: GroupId.V2, change: DecryptedGroupChange): Map<ACI, BlocklistInvite> {
    if (change.newPendingMembers.isEmpty() && change.deletePendingMembers.isEmpty() &&
      change.promotePendingMembers.isEmpty() && change.promotePendingPniAciMembers.isEmpty()) return emptyMap()
    if (!context.getDatabasePath(GatewayDatabase.NAME).exists()) return emptyMap()
    val group = groupId.toString()
    return try {
      val store = GatewayDatabase.get(context.applicationContext as Application)
      store.transaction {
        val accepted = buildMap {
          for (member in change.promotePendingMembers + change.promotePendingPniAciMembers) {
            val aci = ACI.parseOrNull(member.aciBytes) ?: continue
            store.takeBlocklistInvite(group, aci.toString())?.let { put(aci, it) }
          }
        }
        // A cancellation or a fresh manual invitation must not inherit the previous command.
        val reset = change.deletePendingMembers.map { it.serviceIdBytes } + change.newPendingMembers.map { it.serviceIdBytes }
        reset.mapNotNull { ACI.parseOrNull(it) }.forEach { store.takeBlocklistInvite(group, it.toString()) }
        accepted
      }
    } catch (e: Exception) {
      // Missing provenance must never suppress the ordinary blocklist report or enable a broadcast.
      Log.w(TAG, "Unable to track command invitations (${e.javaClass.simpleName}).")
      emptyMap()
    }
  }

  fun notifySharedGroups(context: Context, reportGroup: GroupId.V2, aci: ACI, revision: Int) {
    if (!SignalStore.account.isPrimaryDevice || GatewayRuntime.configuration(context)?.paused != false) return
    val self = SignalStore.account.aci ?: return
    if (aci == self) return
    val subject = aci.toString()
    val platform = SignalGatewayPlatform(context, GatewayDatabase.get(context.applicationContext as Application))
    val message = gatewayReply(
      CommandReply("!!! User {user} has been added to the blocklist!!!", emptyList(), emptyList()),
      mapOf("user" to platform.mention(subject))
    )
    for (record in SignalDatabase.groups.getPushGroupsContainingMember(Recipient.externalPush(aci).id)) {
      if (record.id == reportGroup || !record.hasV2GroupProperties || !record.isActive) continue
      try {
        val chat = Recipient.resolved(record.recipientId)
        if (chat.isBlocked || chat.isHidden) continue
        val group = platform.activeGroup(record.id.toString(), false) ?: continue
        if (!group.canPost || subject !in group.members) continue
        val viewers = group.members - subject - self.toString()
        if (viewers.isEmpty()) continue
        val audience = GatewayAudience(viewers, setOf("blocklist-alert"), blocklistSubject = subject)
        platform.sendOnce("blocklist-alert:$reportGroup:$revision:$subject:${group.id}", 0, "blocklist-alert", chat, message, audience = audience)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to queue a shared group alert (${e.javaClass.simpleName}).")
      }
    }
  }
}
