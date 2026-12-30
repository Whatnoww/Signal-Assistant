/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.concurrent.SerialExecutor
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.assistant.gateway.BlocklistInvite
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.assistant.jobs.GitHubAutoReplyJob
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

    enqueueReport { report(context, groupId, change, commandTarget = commandTarget) }
  }

  /** A verified ordinary command can still report an account when there is no new membership event. */
  fun enqueueCommand(context: Context, groupId: GroupId.V2, aci: ACI, invited: Boolean) {
    enqueueReport {
      val revision = SignalDatabase.groups.getGroupV2Revision(groupId)
      if (invited) reportInvitation(context, groupId, aci, revision)
      else publish(context, groupId, aci, revision, byCommand = true)
    }
  }

  private fun enqueueReport(report: () -> Unit) {
    executor.execute {
      try {
        report()
      } catch (e: Exception) {
        Log.w(TAG, "Failed to process ACI reports (${e.javaClass.simpleName}).")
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
      val accepted = if (isBlocklist) BlocklistAlerts.acceptedInvites(context, groupId, change) else emptyMap()
      val joined = change.addedMembersWithRoles()
      for ((aci, role) in joined) {
        if (!isBlocklist) {
          announceMember(context, groupId, aci)
        } else if (role != Member.Role.ADMINISTRATOR) {
          val previous = accepted[aci]
          publish(context, groupId, aci, change.revision, byCommand = aci == commandTarget || previous != null, previous = previous)
        }
      }

      // Only a successful ordinary command patch carries this marker. Manual invitations still wait for acceptance.
      if (isBlocklist && commandTarget != null && commandTarget !in joined &&
        change.newPendingMembers.any { it.serviceIdBytes == commandTarget.toByteString() }) {
        reportInvitation(context, groupId, commandTarget, change.revision)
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

  private fun reportInvitation(context: Context, groupId: GroupId.V2, aci: ACI, revision: Int) {
    val result = publish(context, groupId, aci, revision, byCommand = true)
    // The serial reporting executor processes acceptance after this write, even on a fast join.
    val store = GatewayDatabase.get(context.applicationContext as Application)
    store.rememberBlocklistInvite(groupId.toString(), aci.toString(), result)
  }

  private fun publish(
    context: Context,
    groupId: GroupId.V2,
    aci: ACI,
    revision: Int,
    byCommand: Boolean,
    previous: BlocklistInvite? = null
  ): BlocklistInvite {
    val announced = previous?.announced == true || announceMember(context, groupId, aci)
    if (previous?.listed == true) return BlocklistInvite(announced, listed = true)

    val result = try {
      GitHubBlocklistUpdater.appendAci(aci.toString())
    } catch (e: Exception) {
      Log.w(TAG, "Failed to append ACI to GitHub (${e.javaClass.simpleName}).")
      GitHubBlocklistUpdater.Result.FAILED
    }
    if (result == GitHubBlocklistUpdater.Result.ADDED) {
      BlocklistCache.shared.invalidate()
      Log.i(TAG, "Reported ACI to ACI-Blocklist")
      if (byCommand) {
        try {
          BlocklistAlerts.notifySharedGroups(context, groupId, aci, revision)
        } catch (e: Exception) {
          // Continue reporting other admissions in the same change.
          Log.w(TAG, "Unable to prepare shared group alerts (${e.javaClass.simpleName}).")
        }
      }
    }
    return BlocklistInvite(announced, listed = result != GitHubBlocklistUpdater.Result.FAILED)
  }

  private fun announceMember(context: Context, groupId: GroupId.V2, aci: ACI): Boolean {
    return try {
      announce(context, groupId, aci, joinRequest = false)
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed to queue ACI announcement (${e.javaClass.simpleName}).")
      false
    }
  }

  private fun announce(context: Context, groupId: GroupId.V2, aci: ACI, joinRequest: Boolean) {
    val group = Recipient.resolved(SignalDatabase.recipients.getOrInsertFromGroupId(groupId))
    val name = Recipient.resolved(RecipientIds.from(aci)).getDisplayName(context)
    val text = if (joinRequest) "!!! User: $name ($aci) in blocklist has requested to join." else "$name $aci"
    // Signal's native group update can claim the same sender, thread and millisecond.
    // With no input thread ID, send returns -1 on insertion failure. Retry only a confirmed collision.
    val self = Recipient.self().id
    repeat(3) {
      val timestamp = GitHubAutoReplyJob.nextSentTimeMillis()
      if (SignalDatabase.messages.getMessageFor(timestamp, self) != null) return@repeat
      val outgoing = OutgoingMessage.text(threadRecipient = group, body = text, expiresIn = 0L, sentTimeMillis = timestamp)
      if (MessageSender.send(context, outgoing, -1L, MessageSender.SendType.SIGNAL, null, null) != -1L) return
      val conflict = SignalDatabase.messages.getMessageFor(timestamp, self)
      if (conflict == null || conflict.toRecipient.id != group.id) error("Could not queue the ACI announcement.")
      if (conflict.body == text) return
    }
    error("Could not allocate a timestamp for the ACI announcement.")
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
