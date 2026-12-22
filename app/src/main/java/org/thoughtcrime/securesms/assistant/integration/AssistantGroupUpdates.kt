/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.integration

import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistReports
import org.thoughtcrime.securesms.assistant.blocklist.addedMembersWithRoles
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.groups.GroupId

/** Signal calls this after commit. A newly discovered group has no prior state to report against. */
internal object AssistantGroupUpdates {
  fun onCommitted(context: Context, groupId: GroupId.V2, change: DecryptedGroupChange?, manualRemovals: Set<String>, commandTarget: ACI?) {
    val departures = change?.let {
      (it.deleteMembers + it.deletePendingMembers.map { member -> member.serviceIdBytes }).mapNotNull { bytes -> ACI.parseOrNull(bytes)?.toString() }
    }.orEmpty()
    val joins = change?.addedMembersWithRoles()?.keys.orEmpty().map { it.toString() }
    GatewayRuntime.groupChanged(groupId.toString(), departures, departures.filter { it in manualRemovals }, joins)
    if (change != null) BlocklistReports.enqueue(context, groupId, change, joins.isNotEmpty(), commandTarget)
  }
}
