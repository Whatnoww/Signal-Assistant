/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.commands

import android.app.Application
import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCommands
import org.thoughtcrime.securesms.assistant.blocklist.ContactBlocklistCheck
import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.gateway.GatewayCommands
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.moderation.AciLookupCommand
import org.thoughtcrime.securesms.assistant.moderation.CleanupCommands
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

internal object CommandController {
  /** Return false when the ordinary reply worker should continue processing this request. */
  fun handle(context: Context, messageId: Long): Boolean {
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return true
    return handle(context, message)
  }

  fun handle(context: Context, message: MessageRecord, wireContactAci: ACI? = null): Boolean {
    if (message.isOutgoing || message.isRemoteDelete) return true
    // A card is its own DM request. Never interpret an accompanying caption as a command.
    if (message is MmsMessageRecord && message.sharedContacts.isNotEmpty()) {
      ContactBlocklistCheck.handle(context, message, wireContactAci)
      return true
    }
    val messageId = message.id
    val body = message.body
    val route = CommandRoute.match(body) ?: return false
    if (route == CommandRoute.XML || route == CommandRoute.OWNER) return false
    val sender = Recipient.resolved(message.fromRecipient.id)
    val recipient = SignalDatabase.threads.getRecipientForThreadId(message.threadId) ?: return true
    if (sender.isBlocked || sender.isSelf || sender.isHidden || recipient.isBlocked || recipient.isHidden) return true
    if (message is MmsMessageRecord && message.quote != null && (!recipient.isPushV2Group || !GroupCommand.replyCandidate(body))) return true
    val config = GatewayRuntime.configuration(context) ?: GatewayRuntime.configuration(context, true) ?: return route == CommandRoute.GATEWAY
    if (config.paused) return true
    val trigger = body.substringBefore(' ')
    if (!config.configured && trigger != BlocklistCommands.TRIGGER && trigger != CleanupCommands.TRIGGER && trigger != "!aci") return route == CommandRoute.GATEWAY
    if (!SignalStore.account.isPrimaryDevice) return true
    val aci = sender.aci.orElse(null)?.toString() ?: return true
    val store = GatewayDatabase.get(context.applicationContext as Application)
    val platform = SignalGatewayPlatform(context, store)
    val document = GitHubAutoReply.configurationDocument(context) ?: return true
    if (trigger == "!aci") {
      val template = document.render(trigger) ?: return true
      AciLookupCommand.handle(context, platform, message, aci, recipient, template)
      return true
    }
    // Cleanup acts in this chat. Only additions require a reporting-group role.
    if (trigger == CleanupCommands.TRIGGER || body == BlocklistCommands.CLEANUP) {
      if (body == BlocklistCommands.CLEANUP && !document.isAvailable(BlocklistCommands.TRIGGER)) return true
      val template = document.render(CleanupCommands.TRIGGER) ?: return true
      CleanupCommands.handle(context, platform, message, sender, recipient, template)
      return true
    }
    if (trigger == BlocklistCommands.TRIGGER) {
      val template = document.render(BlocklistCommands.TRIGGER) ?: return true
      BlocklistCommands.handle(context, platform, message, sender, recipient, template)
      return true
    }
    if (route == CommandRoute.SCAN) {
      if (!document.isAvailable(GroupScanCommand.TRIGGER)) return true
      return GroupScanCommand.handle(context, platform, store, config, sender, recipient, messageId)
    }
    if (route == CommandRoute.HELP) {
      CommandHelp.send(platform, document, config, message, sender, recipient)
      return true
    }

    GatewayCommands(context, store, platform).handle(message, sender, recipient, document, config)
    return true
  }
}
