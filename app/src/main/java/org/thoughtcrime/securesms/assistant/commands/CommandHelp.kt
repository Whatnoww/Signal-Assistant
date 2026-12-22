/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.commands

import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCommands
import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.gateway.GatewayGroupState
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.jobs.GatewayHelpJob
import org.thoughtcrime.securesms.assistant.moderation.CleanupCommands
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.recipients.Recipient

internal object CommandHelp {
  fun send(
    platform: SignalGatewayPlatform,
    document: CommandDocument,
    config: GatewayConfiguration,
    message: MessageRecord,
    sender: Recipient,
    recipient: Recipient
  ) {
    val messageId = message.id
    val aci = sender.requireAci().toString()
    val ordinary = document.render(message.body) ?: return
    if (recipient.isGroup) {
      val state = platform.group(recipient.requireGroupId().toString(), false)
      if (!state.active || !state.canPost) return
      val public = joinReplies(listOf(ordinary) + listOfNotNull(config.help["public"]))
      val root = platform.sendOnce("help:$messageId", 0, "help", recipient, public, paginate = false).single()
      AppDependencies.jobManager.add(GatewayHelpJob(messageId, root))
      return
    }
    val scopes = linkedSetOf("public")
    if (AdminCommands.isAuthorized(BuildConfig.ADMIN_ACI, aci)) scopes += "owner"
    if (document.isAvailable(GroupScanCommand.TRIGGER) && GroupScanCommand.knownAdminGroups(sender).isNotEmpty()) scopes += "dm-group-admin"
    if (document.isAvailable(BlocklistCommands.TRIGGER) && aci in BlocklistCommands.admins(platform, false)) scopes += "blocklist-admin"
    val combined = joinReplies(listOf(ordinary) + scopes.mapNotNull(config.help::get))
    if (combined.text.isNotBlank()) platform.sendOnce("help:$messageId", 0, "help", recipient, combined)
  }

  /** The private reference explains where each command runs, even before the first review. */
  internal fun adminReferenceScopes(document: CommandDocument): Set<String> {
    return buildSet {
      if (document.isAvailable("!groupid")) add("group-admin")
      if (document.isAvailable(GroupScanCommand.TRIGGER)) add("group-scan")
      if (document.isAvailable("!aci")) add("group-aci")
      val blocklist = document.isAvailable(BlocklistCommands.TRIGGER)
      if (document.isAvailable(CleanupCommands.TRIGGER)) {
        add("group-cleanup")
        if (blocklist) add("group-blocklist-cleanup")
      }
      if (blocklist) add("blocklist-admin")
      if (document.isAvailable("!gateway")) addAll(listOf("source-admin", "gateway-admin"))
      val approve = document.isAvailable("!approve")
      val deny = document.isAvailable("!deny")
      if (approve || deny) add("review-admin")
      if (approve) add("review-approve")
      if (deny) add("review-deny")
    }
  }

  /** Resolve each linked source once for all viewers, even in a quiet room. */
  internal fun reviewAdmins(config: GatewayConfiguration, room: GatewayGroupState, group: (String) -> GatewayGroupState): Set<String> =
    config.reviewSources(room.id).filter { it.admin }.flatMap { source ->
      val state = if (source.id == room.id) room else group(source.id)
      source.reviewers(state.admins, room)
    }.toSet()

  internal fun groupHelpScopes(aci: String, state: GatewayGroupState, config: GatewayConfiguration, enabled: Set<String>, reviewers: Set<String>, blocklistAdmins: Set<String>): Set<String> {
    if (!state.active || !state.canPost) return emptySet()
    val scopes = linkedSetOf<String>()
    if (aci in state.admins) {
      scopes += "group-admin"
      scopes += "group-scan"
      scopes += "group-aci"
      val policy = config.groups[state.id]
      if (policy?.throttle != true) {
        scopes += "group-cleanup"
        scopes += "group-blocklist-cleanup"
        if (policy != null && !config.isRoomOnly(policy)) scopes += "source-admin"
        if (config.groups.values.any { it.destination == state.id }) scopes += "gateway-admin"
      }
    }
    if (aci in reviewers) scopes += listOf("review-admin", "review-approve", "review-deny")
    if (aci in blocklistAdmins) scopes += "blocklist-admin"
    return scopes.intersect(enabled)
  }
}
