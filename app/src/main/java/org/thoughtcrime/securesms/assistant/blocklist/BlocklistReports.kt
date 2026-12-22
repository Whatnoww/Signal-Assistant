/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.concurrent.SerialExecutor
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientIds
import org.thoughtcrime.securesms.sms.MessageSender

internal class AciReportingGroups(announcementGroup: String, val blocklistGroup: String) {
  val ids = setOf(announcementGroup, blocklistGroup) - ""
}

internal object BlocklistReports {
  private const val TAG = "BlocklistFunctionalityV1"
  private val executor = SerialExecutor(SignalExecutors.BOUNDED_IO)
  val groups = AciReportingGroups(BuildConfig.ACI_ANNOUNCEMENT_GROUP, BuildConfig.ACI_BLOCKLIST_REPORT_GROUP)

  fun enqueue(context: Context, groupId: GroupId.V2, change: DecryptedGroupChange, hasJoins: Boolean, commandTarget: ACI?) {
    val invitesChanged = groupId.toString() == groups.blocklistGroup &&
      (change.newPendingMembers.isNotEmpty() || change.deletePendingMembers.isNotEmpty())
    if (change.newRequestingMembers.isEmpty() && !hasJoins && !invitesChanged) return

    executor.execute {
      try {
        report(context, groupId, change, commandTarget = commandTarget)
      } catch (e: Exception) {
        Log.w(TAG, "Failed to process ACI reports for $groupId", e)
      }
    }
  }

  fun report(
    context: Context,
    groupId: GroupId.V2,
    change: DecryptedGroupChange,
    reportingGroups: AciReportingGroups = groups,
    commandTarget: ACI? = null
  ) {
    if (groupId.toString() in reportingGroups.ids) {
      val isBlocklist = groupId.toString() == reportingGroups.blocklistGroup
      val acceptedInvites = if (isBlocklist) BlocklistAlerts.acceptedInvites(context, groupId, change, commandTarget) else emptySet()
      for ((aci, role) in change.addedMembersWithRoles()) {
        try {
          announce(context, groupId, aci, joinRequest = false)
        } catch (e: Exception) {
          Log.w(TAG, "Failed to announce added ACI $aci in $groupId", e)
        }

        if (isBlocklist && role != Member.Role.ADMINISTRATOR) {
          val added = try {
            GitHubBlocklistUpdater.appendAci(aci.toString())
          } catch (e: Exception) {
            Log.w(TAG, "Failed to append ACI $aci to GitHub", e)
            false
          }
          if (added) {
            BlocklistCache.shared.invalidate()
            Log.i(TAG, "Reported ACI $aci to ACI-Blocklist")
            if (aci == commandTarget || aci in acceptedInvites) {
              try {
                BlocklistAlerts.notifySharedGroups(context, groupId, aci, change.revision)
              } catch (e: Exception) {
                // Continue reporting other admissions in the same change.
                Log.w(TAG, "Unable to prepare shared group alerts (${e.javaClass.simpleName}).")
              }
            }
          }
        }
      }
    }

    if (GatewayRuntime.paused(context)) return
    if (change.newRequestingMembers.isNotEmpty()) {
      val blocklist = BlocklistCache.shared.get()
      for (requestingMember in change.newRequestingMembers) {
        val aci = ACI.parseOrNull(requestingMember.aciBytes) ?: continue
        if (aci.toString() in blocklist) {
          Log.i(TAG, "Found matching ACI $aci in blocklist")
          announce(context, groupId, aci, joinRequest = true)
        } else {
          Log.v(TAG, "ACI $aci not found in blocklist")
        }
      }
    }
  }

  private fun announce(context: Context, groupId: GroupId.V2, aci: ACI, joinRequest: Boolean) {
    val group = Recipient.resolved(SignalDatabase.recipients.getOrInsertFromGroupId(groupId))
    val name = Recipient.resolved(RecipientIds.from(aci)).getDisplayName(context)
    val text = if (joinRequest) "!!! User: $name ($aci) in blocklist has requested to join." else "$name $aci"
    val outgoing = OutgoingMessage.text(threadRecipient = group, body = text, expiresIn = 0L)
    MessageSender.send(context, outgoing, -1L, MessageSender.SendType.SIGNAL, null, null)
  }
}

// Capture the role at admission. A later role change must not affect a queued report.
internal fun DecryptedGroupChange.addedMembersWithRoles(): Map<ACI, Member.Role> = buildMap {
  for (member in newMembers + promotePendingMembers + promotePendingPniAciMembers) {
    ACI.parseOrNull(member.aciBytes)?.let { put(it, member.role) }
  }
  for (member in promoteRequestingMembers) {
    ACI.parseOrNull(member.aciBytes)?.let { put(it, member.role) }
  }
}
