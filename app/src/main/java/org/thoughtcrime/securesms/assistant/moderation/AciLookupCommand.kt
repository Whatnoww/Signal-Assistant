/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.moderation

import android.content.Context
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.recipients.Recipient

internal object AciLookupCommand {
  fun handle(context: Context, platform: SignalGatewayPlatform, message: MessageRecord, sender: String, chat: Recipient, template: CommandReply) {
    if (!chat.isPushV2Group || message.isOutgoing || message.isRemoteDelete) return
    val mentions = SignalDatabase.mentions.getMentionsForMessage(message.id)
    val command = try {
      GroupCommand.parse(message.body, mentions) as? GroupCommand.Aci ?: return
    } catch (_: IllegalArgumentException) {
      return
    }
    val groupId = chat.requireGroupId().toString()
    val local = platform.activeGroup(groupId, false) ?: return
    if (sender !in local.admins) return
    val group = platform.activeGroup(groupId, true) ?: return
    if (!group.canPost || sender !in group.admins) return
    val target = Recipient.resolved(command.target.recipientId)
    val aci = target.aci.orElse(null)?.toString() ?: return
    if (aci !in group.members) return
    val latest = SignalDatabase.messages.getMessageRecordOrNull(message.id) ?: return
    if (latest.isRemoteDelete || latest.body != message.body || SignalDatabase.mentions.getMentionsForMessage(message.id) != mentions || GatewayRuntime.paused(context)) return

    // Local contact names and phone numbers must not be disclosed to the group's admins.
    val name = target.username.orElse(target.profileName.toString())
    val username = if (name.isBlank()) platform.mention(aci) else GatewayText(name)
    val reply = gatewayReply(template, mapOf("username" to username, "aci" to GatewayText(aci)))
    val admins = group.admins.intersect(local.admins) - Recipient.self().requireAci().toString()
    platform.sendOnce("aci:${message.id}", 0, "aci", chat, reply, invocation = message.id, audience = GatewayAudience(admins, setOf("aci-admin")))
  }
}
