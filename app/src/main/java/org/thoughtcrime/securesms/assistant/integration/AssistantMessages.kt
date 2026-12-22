/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.integration

import org.signal.core.models.ServiceId.ACI
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.assistant.commands.CommandRoute
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.assistant.jobs.GitHubAutoReplyJob
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messages.BatchCache
import org.thoughtcrime.securesms.messages.SignalServiceProtoUtil.isMediaMessage
import org.thoughtcrime.securesms.messages.SignalServiceProtoUtil.isStoryReaction
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.internal.push.DataMessage

/** Queue work in the same receive batch as the stored message. Screening is independent of command handling. */
internal object AssistantMessages {
  fun onInserted(message: DataMessage, sender: Recipient, groupId: GroupId.V2?, id: Long, acceptsCommands: Boolean, batch: BatchCache) {
    if (sender.isSelf || sender.isBlocked) return
    if (acceptsCommands) commandJob(message, sender, groupId != null, id)?.let(batch::addJob)
    if (groupId != null && message.storyContext == null && !message.isStoryReaction &&
      (message.isMediaMessage || message.body != null) && GatewayRuntime.observes(groupId.toString())) {
      batch.addJob(GatewayWorkJob(id, true, groupId.toString()))
    }
  }

  private fun commandJob(message: DataMessage, sender: Recipient, inGroup: Boolean, id: Long): Job? {
    if (message.attachments.isNotEmpty() || message.sticker != null || message.preview.isNotEmpty()) return null
    if (message.quote != null && (!inGroup || !message.isCommandReply())) return null

    if (message.contact.isNotEmpty()) {
      if (inGroup || sender.isHidden || !SignalStore.account.isPrimaryDevice || !GitHubAutoReply.isConfigured()) return null
      // The legacy contact mapper discards the wire ACI. A card's caption never acts as a command.
      val wireAci = if (RemoteConfig.contactSharingV2) null else ACI.parseOrNull(message.contact.singleOrNull()?.aciBinary)?.takeIf { it.isValid }
      return GatewayCommandJob(id, wireAci)
    }

    val route = CommandRoute.match(message.body, GitHubAutoReply.isConfigured()) ?: return null
    return if (route.useGatewayJob(inGroup)) GatewayCommandJob(id, requiresQuote = message.quote != null) else GitHubAutoReplyJob(id)
  }

  private fun DataMessage.isCommandReply(): Boolean {
    val target = quote ?: return false
    return (target.id ?: 0L) > 0 && target.groupId == null && GroupCommand.replyCandidate(body.orEmpty()) &&
      contact.isEmpty() && bodyRanges.none { it.mentionAci != null || it.mentionAciBinary != null } &&
      pollCreate == null && pollVote == null && pollTerminate == null && pinMessage == null && unpinMessage == null && adminDelete == null
  }
}
