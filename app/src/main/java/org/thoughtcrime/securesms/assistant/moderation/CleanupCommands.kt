/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.moderation

import android.content.Context
import org.signal.core.models.ServiceId
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.groups.GroupChangeBusyException
import org.signal.core.util.groups.GroupChangeException
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCache
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCommands
import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.gateway.GatewayRoleChangedException
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.RecipientTable.RegisteredState
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.GroupRecord
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.util.MessageConstraintsUtil
import java.io.IOException
import kotlin.time.Duration.Companion.hours

internal object CleanupCommands {
  const val TRIGGER = "!cleanup"

  fun handle(context: Context, platform: SignalGatewayPlatform, message: MessageRecord, sender: Recipient, chat: Recipient, template: CommandReply) {
    if (!isOriginalCommand(message) || !SignalStore.account.isRegistered) return
    val local = GroupScanCommand.authorizedGroup(chat, sender) ?: return
    val groupId = local.id.requireV2()
    val mentions = SignalDatabase.mentions.getMentionsForMessage(message.id)
    fun parse(record: MessageRecord) = try {
      GroupCommand.parse(record, mentions)
    } catch (_: IllegalArgumentException) {
      null
    }
    val command = parse(message)
    val isReply = message is MmsMessageRecord && message.quote != null

    fun reply(status: String) {
      val response = gatewayReply(template, mapOf("operation_status" to GatewayText(status)))
      platform.sendOnce("cleanup:${message.id}", 0, "cleanup", sender, response, invocation = message.id)
    }

    fun deleteHistory(author: Recipient, status: String) {
      val cutoff = SignalStore.misc.estimatedServerTime - 48.hours.inWholeMilliseconds
      val ids = SignalDatabase.messages.getAdminDeleteCandidateIds(message.threadId, author.id, cutoff)
      val count = deleteMessages(message.threadId, ids) { it.id == author.id }
      reply("$status Requested admin deletion of ${quantity(count, "eligible message")}.")
    }

    fun authorizedGroup(): GroupRecord? {
      if (!SignalStore.account.isPrimaryDevice || !SignalStore.account.isRegistered) return null
      val actor = Recipient.resolved(sender.id)
      if (actor.isSelf || actor.isBlocked || actor.isHidden) return null
      val latest = SignalDatabase.messages.getMessageRecordOrNull(message.id) ?: return null
      if (!isOriginalCommand(latest) || latest.body != message.body || latest.threadId != message.threadId ||
        latest.fromRecipient.id != actor.id || SignalDatabase.mentions.getMentionsForMessage(message.id) != mentions ||
        parse(latest) != command) return null
      val config = platform.configuration(false) ?: return null
      if (config.paused || config.groups[groupId.toString()]?.throttle == true) return null
      val document = GitHubAutoReply.configurationDocument(context) ?: return null
      if (!document.isAvailable(TRIGGER)) return null
      if (command == GroupCommand.BlocklistCleanup && !document.isAvailable(BlocklistCommands.TRIGGER)) return null
      return GroupScanCommand.authorizedGroup(chat, actor)
    }

    try {
      GroupManager.forceSanityUpdateFromServer(context, local.requireV2GroupProperties().groupMasterKey, platform.now())
      val group = authorizedGroup() ?: return
      if (command == GroupCommand.BlocklistCleanup) {
        if (!group.isAdmin(Recipient.self())) return reply("Signal Assistant needs admin rights in this group.")
        return cleanupBlocklist(context, sender, message.threadId, ::authorizedGroup, ::reply)
      }
      if (command !is GroupCommand.Cleanup || (isReply && command.target == null)) {
        return reply("Reply to the person's message with !cleanup or use !cleanup @user with one Signal mention. Send !cleanup on its own for group cleanup.")
      }
      if (!group.isAdmin(Recipient.self())) return reply("Signal Assistant needs admin rights in this group.")

      val target = command.target?.let { Recipient.resolved(it) }
      val members: Set<ACI>
      val bans: Set<ServiceId>
      if (target == null) {
        members = unregisteredMembers(group, sender)
        bans = group.requireV2GroupProperties().bannedMembers
        if (members.isEmpty() && bans.isEmpty()) return reply("No unregistered members or group bans to clear.")
      } else {
        if (target.isSelf || target.id == sender.id || !target.aci.isPresent) {
          return reply("Choose another person in this group.")
        }
        if (!group.memberLevel(target).isInGroup) {
          if (!isReply) return reply("Mention another current member of this group.")
          return deleteHistory(target, "The author is no longer in this group.")
        }
        members = setOf(target.requireAci())
        bans = emptySet()
      }

      // Only a targeted removal should announce the membership change to the group.
      val sendToMembers = target != null
      GatewayGroupActions.applyAdminCleanup(context, groupId, members, bans, sendToMembers) {
        // Signal runs this under the group lock and again after any conflict rebase.
        val current = authorizedGroup() ?: throw GatewayRoleChangedException()
        if (!current.isAdmin(Recipient.self())) throw GatewayRoleChangedException()
        if (target == null) {
          if (!unregisteredMembers(current, sender).containsAll(members)) throw GatewayRoleChangedException()
        } else if (!current.memberLevel(target).isInGroup) {
          throw GatewayRoleChangedException()
        }
      }

      val updated = authorizedGroup() ?: return
      val properties = updated.requireV2GroupProperties()
      if (properties.decryptedGroup.members.any { ACI.parseOrNull(it.aciBytes) in members } || properties.bannedMembers.any { it in bans }) {
        return reply("Could not confirm the group update. Check the current group membership and bans.")
      }
      if (target == null) {
        reply("Removed ${quantity(members.size, "unregistered member")}. Cleared ${quantity(bans.size, "group ban")}.")
      } else if (updated.isAdmin(Recipient.self())) {
        deleteHistory(target, "Removed the member.")
      } else {
        reply("Removed the member. Signal Assistant lost admin rights before it could delete messages.")
      }
    } catch (e: GroupChangeBusyException) {
      throw e
    } catch (_: GatewayRoleChangedException) {
      // The command, permissions or registration status changed while waiting for the group lock.
      if (authorizedGroup() != null) reply("The group changed during cleanup. Check its current state and try again.")
    } catch (_: GroupChangeException) {
      if (authorizedGroup() != null) reply("Could not complete cleanup. Check the group and try again.")
    } catch (_: IOException) {
      if (authorizedGroup() != null) reply("Could not confirm cleanup with Signal. Check the group before trying again.")
    }
  }

  private fun quantity(count: Int, label: String) = "$count $label" + if (count == 1) "" else "s"

  private fun isOriginalCommand(message: MessageRecord): Boolean =
    !message.isOutgoing && !message.isRemoteDelete && !message.isUpdate && !message.isEditMessage && (message as? MmsMessageRecord)?.latestRevisionId == null

  private fun unregisteredMembers(group: GroupRecord, sender: Recipient): Set<ACI> {
    val ids = group.requireV2GroupProperties().getMemberRecipientIds(GroupTable.MemberSet.FULL_MEMBERS_EXCLUDING_SELF)
    // Unknown registration is not evidence that an account has been deleted.
    return SignalDatabase.recipients.getExistingRecords(ids).values
      .filter { it.id != sender.id && it.registered == RegisteredState.NOT_REGISTERED }
      .mapNotNullTo(mutableSetOf()) { it.aci }
  }

  private fun cleanupBlocklist(
    context: Context,
    sender: Recipient,
    threadId: Long,
    authorizedGroup: () -> GroupRecord?,
    reply: (String) -> Unit
  ) {
    // Fetch once, outside the group lock. Never remove people using a failed refresh's fallback cache.
    val blocklist = BlocklistCache.shared.refresh() ?: run {
      if (authorizedGroup() != null) reply("Could not refresh the ACI-Blocklist. No cleanup was performed.")
      return
    }
    val self = Recipient.self()
    val protectedAcis = setOf(self.requireAci(), sender.requireAci())
    fun currentGroup(): GroupRecord {
      val current = authorizedGroup() ?: throw GatewayRoleChangedException()
      if (!current.isAdmin(self) || BlocklistCache.shared.cached() != blocklist) throw GatewayRoleChangedException()
      return current
    }
    fun matches(aci: ACI) = aci.isValid && aci !in protectedAcis && aci.toString() in blocklist
    fun listedMembers(group: GroupRecord): Set<ACI> = group.requireV2GroupProperties().decryptedGroup.members
      .mapNotNullTo(mutableSetOf()) { ACI.parseOrNull(it.aciBytes)?.takeIf(::matches) }

    val group = currentGroup()
    if (blocklist.isEmpty()) return reply("The ACI-Blocklist is empty. No cleanup was needed.")
    val members = listedMembers(group)
    if (members.isNotEmpty()) {
      GatewayGroupActions.applyAdminCleanup(context, group.id.requireV2(), members, emptySet(), true) {
        if (listedMembers(currentGroup()) != members) throw GatewayRoleChangedException()
      }
      if (listedMembers(currentGroup()).isNotEmpty()) {
        return reply("Could not confirm removal of all listed members. No message deletions were requested.")
      }
    }

    // Message authors can outlive their membership. Scan this thread once, oldest first.
    val cutoff = SignalStore.misc.estimatedServerTime - 48.hours.inWholeMilliseconds
    val ids = SignalDatabase.messages.getBlocklistAdminDeleteCandidateIds(threadId, cutoff, blocklist)
    if (ids.isNotEmpty()) currentGroup()
    val requested = deleteMessages(threadId, ids) { author ->
      Recipient.resolved(author.id).aci.orElse(null)?.let(::matches) == true
    }
    reply("Removed ${quantity(members.size, "blocklisted member")}. Requested admin deletion of ${quantity(requested, "eligible message")}.")
  }

  private fun deleteMessages(threadId: Long, ids: List<Long>, matches: (Recipient) -> Boolean): Int {
    val messages = SignalDatabase.messages
    var requested = 0
    for (id in ids) {
      val record = messages.getMessageRecordOrNull(id) ?: continue
      if (record.threadId != threadId || record.isOutgoing || (record as? MmsMessageRecord)?.latestRevisionId != null || !matches(record.fromRecipient)) continue
      if (!MessageConstraintsUtil.isAdminDeleteEligible(record, isResend = false)) continue
      MessageSender.sendAdminDelete(id)
      requested++
    }
    return requested
  }
}
