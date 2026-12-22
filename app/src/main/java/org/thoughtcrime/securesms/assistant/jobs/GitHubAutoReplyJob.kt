/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.assistant.jobs

import android.app.Application
import android.content.Context
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.commands.AdminCommands
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.commands.CommandRoute
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.CommandStyle
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.addStyle
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.jobs.BaseJob
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.util.MessageUtil
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/** Prepares a reply; the usual Signal send jobs handle delivery, retrying and linked-device sync. */
class GitHubAutoReplyJob private constructor(parameters: Parameters, private val requestId: Long) : BaseJob(parameters) {
  constructor(requestId: Long) : this(
    Parameters.Builder()
      .setQueue(KEY)
      .setMaxAttempts(1)
      .setLifespan(TimeUnit.HOURS.toMillis(1))
      .addConstraint(NetworkConstraint.KEY)
      .build(),
    requestId
  )

  override fun getFactoryKey(): String = KEY

  override fun serialize(): ByteArray? = JsonJobData.Builder().putLong("request_id", requestId).serialize()

  override fun onRun() {
    try { prepareReply() } finally { GatewayRuntime.releaseUnsentInvocation(context, requestId) }
  }

  private fun prepareReply() {
    val request = SignalDatabase.messages.getMessageRecordOrNull(requestId) ?: return
    if (request.isOutgoing || request.isRemoteDelete || request.fromRecipient.isSelf || request.fromRecipient.isBlocked) return
    val route = CommandRoute.match(request.body, GitHubAutoReply.isConfigured()) ?: return
    val recipient = SignalDatabase.threads.getRecipientForThreadId(request.threadId) ?: return
    val ownerRecovery = request.body in setOf("!admin enable all", "!admin disable all") &&
      AdminCommands.isAuthorized(org.thoughtcrime.securesms.BuildConfig.ADMIN_ACI, request.fromRecipient.aci.orElse(null)?.toString())
    if (GatewayRuntime.paused(context) && !ownerRecovery) return
    if (CommandController.handle(context, requestId)) return
    val ownerDm = route == CommandRoute.OWNER && !recipient.isGroup &&
      AdminCommands.isAuthorized(org.thoughtcrime.securesms.BuildConfig.ADMIN_ACI, request.fromRecipient.aci.orElse(null)?.toString())
    if (!canReply(recipient, request.threadId) && !ownerDm) return

    val isScan = route == CommandRoute.SCAN
    if (isScan && GroupScanCommand.authorizedGroup(recipient, request.fromRecipient) == null) return
    val isAdmin = route == CommandRoute.OWNER
    if (!isScan && !isAdmin && screeningBlocksDirectory(context, recipient, request)) return
    val cached = if (isAdmin) null else GitHubAutoReply.getCachedReplyFor(context, request.body)
    val reply = if (isAdmin) {
      GitHubAutoReply.getAdminReply(
        context,
        request.body,
        request.fromRecipient.aci.orElse(null)?.toString(),
        recipient.groupId.orElse(null)?.takeIf { it.isV2 }?.toString()
      )
    } else {
      cached ?: GitHubAutoReply.getReplyFor(context, request.body) ?: return
    }
    // Recheck after the network work, in case the request was removed or the chat was blocked/left.
    val latestRequest = SignalDatabase.messages.getMessageRecordOrNull(requestId) ?: return
    if (latestRequest.isRemoteDelete || latestRequest.body != request.body || Recipient.resolved(request.fromRecipient.id).isBlocked) return
    val latestRecipient = Recipient.resolved(recipient.id)
    if (!canReply(latestRecipient, request.threadId) && !ownerDm) return
    if (GatewayRuntime.paused(context) && !ownerRecovery) return

    val shouldRefresh = isScan || (cached != null && GitHubAutoReply.needsRefresh(request.body))
    if (!isScan && !isAdmin && latestRecipient.isGroup && GitHubAutoReply.configurationDocument(context)?.isGroupDirectoryCommand(request.body) == true) {
      sendGroupDirectoryReply(latestRecipient, Recipient.resolved(request.fromRecipient.id), reply, shouldRefresh)
      return
    }
    val finalReply = if (isScan) {
      val group = GroupScanCommand.authorizedGroup(latestRecipient, Recipient.resolved(request.fromRecipient.id)) ?: return
      GroupScanCommand.reply(reply, group)
    } else {
      reply
    }
    val replies = if (isScan) GroupScanCommand.pages(finalReply) else listOf(finalReply)
    val audience = if (isScan) GatewayAudience.scan(GroupScanCommand.authorizedGroup(latestRecipient, Recipient.resolved(request.fromRecipient.id)) ?: return) else null
    val replyIds = mutableListOf<Long>()
    for (page in replies) {
      val outgoing = sendReply(context, page, latestRecipient, request.threadId, invocation = requestId, ownerRecovery = ownerRecovery, audience = audience) ?: return
      if (!shouldRefresh) continue
      val inserted = SignalDatabase.messages.getMessageFor(outgoing.sentTimeMillis, Recipient.self().id)
      if (inserted == null || inserted.threadId != request.threadId || !inserted.isOutgoing) return
      replyIds += inserted.id
    }
    if (shouldRefresh && replyIds.isNotEmpty()) {
      AppDependencies.jobManager.add(
        GitHubAutoReplyRefreshJob(requestId, replyIds.first(), replies.first().contentHash(), replyIds.drop(1), replies.drop(1).map { it.contentHash() })
      )
    }
  }

  private fun sendGroupDirectoryReply(group: Recipient, sender: Recipient, reply: CommandReply, refresh: Boolean) {
    if (!sender.isIndividual || !sender.isRegistered || sender.isBlocked || sender.isHidden || sender.isSelf) return
    val aci = sender.aci.orElse(null)?.toString() ?: return
    val store = GatewayDatabase.get(context.applicationContext as Application)
    val platform = SignalGatewayPlatform(context, store)
    val cooldownMinutes = platform.configuration(false)?.defaults?.groupReplyCooldownMinutes ?: return
    val delivery = store.reserveGroupReply(group.requireGroupId().toString(), aci, requestId, System.currentTimeMillis(), TimeUnit.MINUTES.toMillis(cooldownMinutes), ::nextSentTimeMillis) ?: return
    val target = if (delivery.privately) sender else group
    // The scoped private-send path preserves contact/profile-sharing state, including
    // noncontacts. Stable timestamps keep retries on the same destination and message.
    val replyId = platform.sendOnce("groups:$requestId:response", 0, "groups", target, reply,
      invocation = requestId, paginate = false, sentAt = delivery.responseAt).single()
    if (refresh) AppDependencies.jobManager.add(GitHubAutoReplyRefreshJob(requestId, replyId, reply.contentHash(), privateReply = delivery.privately))
    if (delivery.privately) {
      val original = SignalDatabase.messages.getMessageRecordOrNull(requestId) ?: return
      val dm = SignalDatabase.messages.getMessageRecordOrNull(replyId) ?: return
      if (original.isRemoteDelete || dm.isFailed || dm.isRemoteDelete || platform.configuration(false)?.paused != false) return
      val messageId = MessageId(requestId)
      // Replaying the invocation must not queue a second reaction or overwrite a manual one.
      if (SignalDatabase.reactions.getReactions(messageId).none { it.author == Recipient.self().id }) {
        MessageSender.sendNewReaction(context, messageId, "📩")
      }
    }
  }

  override fun onShouldRetry(e: Exception): Boolean = false

  override fun onFailure() {
    Log.w(TAG, "Unable to prepare GitHub command reply.")
  }

  class Factory : Job.Factory<GitHubAutoReplyJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): GitHubAutoReplyJob {
      return GitHubAutoReplyJob(parameters, JsonJobData.deserialize(serializedData).getLong("request_id"))
    }
  }

  companion object {
    const val KEY = "GitHubAutoReplyJob"
    private val TAG = Log.tag(GitHubAutoReplyJob::class)
    private val lastSentTimeMillis = AtomicLong()

    /** Check the original group even when the directory would be sent or edited by DM. */
    internal fun screeningBlocksDirectory(context: Context, group: Recipient, request: MessageRecord): Boolean {
      if (!group.isPushV2Group || !context.getDatabasePath(GatewayDatabase.NAME).exists()) return false
      val aci = Recipient.resolved(request.fromRecipient.id).aci.orElse(null)?.toString() ?: return false
      val store = GatewayDatabase.get(context.applicationContext as Application)
      return store.hasActiveReview(group.requireGroupId().toString(), aci) &&
        GitHubAutoReply.configurationDocument(context)?.isGroupDirectoryCommand(request.body) == true
    }

    internal fun canReply(recipient: Recipient, threadId: Long): Boolean {
      if (recipient.isBlocked || recipient.isSelf || recipient.isHidden) return false
      if (!recipient.isGroup) {
        // Accepted Signal-only contacts use profile sharing; mutual group membership alone is insufficient.
        return recipient.isIndividual && recipient.isRegistered &&
          (recipient.isSystemContact || recipient.isProfileSharing) &&
          RecipientUtil.isMessageRequestAccepted(threadId, recipient)
      }
      if (!recipient.isPushGroup || !recipient.isActiveGroup) return false
      if (!RecipientUtil.isMessageRequestAccepted(threadId, recipient)) return false
      val group = SignalDatabase.groups.getGroup(recipient.id).orElse(null) ?: return false
      return group.isActive && (!group.isAnnouncementGroup || group.isAdmin(Recipient.self()))
    }

    internal fun nextSentTimeMillis(): Long = lastSentTimeMillis.updateAndGet { maxOf(System.currentTimeMillis(), it + 1) }

    internal fun sendReply(context: Context, reply: CommandReply, recipient: Recipient, threadId: Long, messageToEdit: Long = 0, timestamp: Long = nextSentTimeMillis(), quote: org.thoughtcrime.securesms.mms.QuoteModel? = null, invocation: Long = 0, ownerRecovery: Boolean = false, audience: GatewayAudience? = null): OutgoingMessage? {
      if (reply.text.isBlank()) return null
      if (reply.text.toByteArray(Charsets.UTF_8).size > MessageUtil.MAX_TOTAL_BODY_SIZE_BYTES) {
        Log.w(TAG, "Command reply exceeds Signal's maximum message size.")
        return null
      }
      val ranges = BodyRangeList.Builder()
      reply.styles.forEach { range ->
        val style = when (range.style) {
          CommandStyle.BOLD -> BodyRangeList.BodyRange.Style.BOLD
          CommandStyle.ITALIC -> BodyRangeList.BodyRange.Style.ITALIC
          CommandStyle.STRIKETHROUGH -> BodyRangeList.BodyRange.Style.STRIKETHROUGH
          CommandStyle.MONOSPACE -> BodyRangeList.BodyRange.Style.MONOSPACE
          CommandStyle.SPOILER -> BodyRangeList.BodyRange.Style.SPOILER
        }
        ranges.addStyle(style, range.start, range.length)
      }
      val split = MessageUtil.getSplitMessage(context, reply.text)
      val outgoing = OutgoingMessage(
        threadRecipient = recipient,
        sentTimeMillis = timestamp,
        body = split.body,
        attachments = split.textSlide.map { listOf(it.asAttachment()) }.orElse(emptyList()),
        bodyRanges = ranges.build(),
        mentions = reply.mentions,
        expiresIn = recipient.expiresInSeconds.seconds.inWholeMilliseconds,
        isSecure = true,
        messageToEdit = messageToEdit,
        outgoingQuote = quote
      )
      val audienceMetadata = audience?.let { GatewayAudience.reserve(context, it, timestamp, invocation) }
      GatewayRuntime.prepareSend(context, recipient, timestamp, invocation, ownerRecovery)
      if (audience == null) MessageSender.send(context, outgoing, threadId, MessageSender.SendType.SIGNAL, null, null)
      else MessageSender.sendAssistantGroupReply(context, outgoing, threadId, requireNotNull(audienceMetadata))
      return outgoing
    }
  }
}
