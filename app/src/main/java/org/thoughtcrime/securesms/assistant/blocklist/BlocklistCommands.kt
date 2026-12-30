/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.content.Context
import org.signal.core.util.groups.GroupChangeBusyException
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.gateway.GatewayGroupState
import org.thoughtcrime.securesms.assistant.gateway.GatewayRoleChangedException
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.groups.BlocklistGroupActions
import org.thoughtcrime.securesms.groups.BlocklistGroupActions.Action
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

/** The reporting group's administrators can act from any shared V2 group. */
internal object BlocklistCommands {
  const val TRIGGER = "!blocklist"
  const val CLEANUP = "$TRIGGER cleanup"

  fun admins(platform: SignalGatewayPlatform, fresh: Boolean): Set<String> {
    val id = BlocklistReports.groups.blocklistGroup.ifEmpty { return emptySet() }
    return platform.groupOrNull(id, fresh)?.takeIf { it.active }?.admins.orEmpty()
  }

  fun handle(context: Context, platform: SignalGatewayPlatform, message: MessageRecord, sender: Recipient, chat: Recipient, template: CommandReply) {
    if (!chat.isPushV2Group || message.isOutgoing || message.isRemoteDelete) return
    val source = chat.requireGroupId().toString()
    val destination = BlocklistReports.groups.blocklistGroup
    val actor = sender.aci.orElse(null)?.toString() ?: return
    if (actor !in admins(platform, false)) return

    fun reply(status: String) {
      val response = gatewayReply(template, mapOf("operation_status" to GatewayText(status)))
      platform.sendOnce("blocklist:${message.id}", 0, "blocklist", sender, response, invocation = message.id)
    }

    val mentions = SignalDatabase.mentions.getMentionsForMessage(message.id)
    val command = try {
      GroupCommand.parse(message, mentions) as? GroupCommand.BlocklistAdd
    } catch (_: IllegalArgumentException) {
      null
    }
    try {
      val origin = platform.groupOrNull(source, true) ?: return
      if (!origin.active || actor !in origin.members) return
      val group = if (source == destination) origin else platform.groupOrNull(destination, true) ?: return
      if (!group.active || actor !in group.admins) return
      if (command == null) return reply("Reply to the person’s message with !blocklist add, even after they leave, or use !blocklist add @user or !blocklist add admin @user with one Signal mention.")
      val target = Recipient.resolved(command.target)
      val account = target.aci.orElse(null)?.takeIf { it.isValid }
      if (target.isSelf || account == null) return reply("Choose another person with a valid Signal account.")
      val aci = account.toString()
      // Only a verified original in this chat can identify a former member.
      if (!command.quoted && aci !in origin.members) return reply("Choose a current member of the group.")
      if (aci in group.admins) return reply("That person is already a blocklist group admin.")
      if (command.admin && aci in group.invites) return reply("Cancel the pending ordinary invitation before adding them as an admin.")
      if (command.admin && aci in group.banned) return reply("That person is banned from the blocklist group.")
      val reportGroup = GroupId.parseOrThrow(destination).requireV2()
      // Check before the group update can trigger a report. A failed refresh never means an account is clean.
      val listStatus = if (command.admin) "" else when (BlocklistCache.shared.refresh()?.contains(aci)) {
        true -> "Already on the ACI-Blocklist."
        false -> "Not on the ACI-Blocklist before this request."
        null -> "Could not check the ACI-Blocklist."
      }

      fun currentGroup(): GatewayGroupState {
        if (!stillRequested(context, message, mentions, command)) throw GatewayRoleChangedException()
        val chatState = platform.groupOrNull(source, false) ?: throw GatewayRoleChangedException()
        if (!chatState.active || actor !in chatState.members || (!command.quoted && aci !in chatState.members)) throw GatewayRoleChangedException()
        val current = platform.groupOrNull(destination, false) ?: throw GatewayRoleChangedException()
        if (!current.active || actor !in current.admins || aci in current.admins) throw GatewayRoleChangedException()
        return current
      }

      if (!command.admin && (aci in group.members || aci in group.invites)) {
        val current = currentGroup()
        val invited = aci in current.invites
        if (!invited && aci !in current.members) return
        BlocklistReports.enqueueCommand(context, reportGroup, account, invited)
        val membership = if (invited) "Already invited." else "Already a member."
        return reply("$membership $listStatus Report queued.")
      }
      val action = when {
        aci in group.members -> Action.PROMOTE
        aci in group.requests -> Action.APPROVE
        else -> Action.ADD
      }
      val needsAdmin = command.admin || action == Action.APPROVE || aci in group.banned
      fun canApply(state: GatewayGroupState) = state.canAdd && (state.botAdmin || (!needsAdmin && aci !in state.banned))
      if (!canApply(group)) return reply("Assistant needs permission to perform this action in the blocklist group. $listStatus".trimEnd())

      try {
        BlocklistGroupActions.apply(context, reportGroup, target, action, command.admin) {
          // A normal ADD clears only this account's ban in the same native patch as the add or invite.
          val current = currentGroup()
          if (!canApply(current) || aci in current.invites) throw GatewayRoleChangedException()
          if (aci in current.banned && (command.admin || action != Action.ADD)) throw GatewayRoleChangedException()
          if ((aci in current.members) != (action == Action.PROMOTE) || current.requests[aci] != group.requests[aci]) throw GatewayRoleChangedException()
        }
      } catch (e: Exception) {
        if (command.admin || e is GroupChangeBusyException || e is GatewayRoleChangedException) throw e
        // The native operation can fail after commit. Check the resulting membership before reporting.
        Log.w("BlocklistCommands", "Group add failed (${e.javaClass.simpleName}). Checking membership.")
      }
      val updated = if (command.admin) platform.groupOrNull(destination, false) ?: return else currentGroup()
      val status = when {
        action == Action.PROMOTE && aci in updated.admins -> "Promoted to admin. Existing blocklist entries are unchanged."
        command.admin && aci in updated.admins -> "Added as a blocklist group admin. No spam report was submitted."
        !command.admin && aci in updated.members -> "Added as a member. $listStatus Report queued."
        !command.admin && aci in updated.invites -> "Invited as a member. $listStatus Report queued without waiting for acceptance."
        !command.admin && canApply(updated) -> {
          // With no new membership event, the command itself must queue the report.
          BlocklistReports.enqueueCommand(context, reportGroup, account, invited = false)
          "Could not add or invite this account. $listStatus Report queued."
        }
        else -> "Could not confirm the requested membership. Check the blocklist group."
      }
      reply(status)
    } catch (e: GroupChangeBusyException) {
      throw e
    } catch (_: GatewayRoleChangedException) {
      return
    } catch (_: BlocklistGroupActions.AdminProfileUnavailableException) {
      reply("Could not add this admin directly. Ask them to share their Signal profile with Assistant, then try again. No ordinary invitation was sent.")
    } catch (_: Exception) {
      reply("Could not complete the blocklist group update. Check membership and try again.")
    }
  }

  private fun stillRequested(context: Context, message: MessageRecord, mentions: List<Mention>, command: GroupCommand.BlocklistAdd): Boolean {
    if (!SignalStore.account.isPrimaryDevice || GatewayRuntime.paused(context)) return false
    val latest = SignalDatabase.messages.getMessageRecordOrNull(message.id) ?: return false
    if (latest.isRemoteDelete || latest.body != message.body || latest.threadId != message.threadId || latest.fromRecipient.id != message.fromRecipient.id ||
      SignalDatabase.mentions.getMentionsForMessage(message.id) != mentions) return false
    try {
      if (GroupCommand.parse(latest, mentions) != command) return false
    } catch (_: IllegalArgumentException) {
      return false
    }
    val sender = Recipient.resolved(message.fromRecipient.id)
    if (sender.isBlocked || sender.isHidden || sender.isSelf) return false
    return GitHubAutoReply.configurationDocument(context)?.isAvailable(TRIGGER) == true
  }
}
