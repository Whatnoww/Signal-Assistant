/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.assistant.blocklist

import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.splitByByteLength
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.GatewayStore
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.jobs.GatewayDmScanRefreshJob
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.GroupRecord
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.api.messages.SignalServiceMessageLimits
import java.util.concurrent.TimeUnit

internal object GroupScanCommand {
  const val TRIGGER = "!scan"

  /** Return false after authorizing a group scan so the cache-first reply worker can render it. */
  fun handle(
    context: Context,
    platform: SignalGatewayPlatform,
    store: GatewayStore,
    config: GatewayConfiguration,
    sender: Recipient,
    recipient: Recipient,
    messageId: Long
  ): Boolean {
    val aci = sender.requireAci().toString()
    val duration = TimeUnit.MINUTES.toMillis(if (recipient.isGroup) config.defaults.groupScanMinutes else config.defaults.dmScanMinutes)
    if (recipient.isGroup && authorizedGroup(recipient, sender) == null) return true
    val remaining = store.reserveCooldown("scan:$aci:${if (recipient.isGroup) recipient.id else "dm"}", messageId, platform.now(), duration)
    if (remaining > 0) {
      val minutes = (remaining + 59_999) / 60_000
      val reply = platform.template("scan_cooldown", mapOf(
        "remaining_time" to GatewayText("$minutes minutes"),
        "remaining_minutes" to GatewayText(minutes.toString())
      ))
      platform.sendOnce("cooldown:$messageId", 0, "scan", recipient, reply)
      return true
    }
    if (recipient.isGroup) return false
    try {
      val reply = dmScanReply(context, sender, platform)
      val ids = platform.sendOnce("dm-scan:$messageId", 0, "scan", sender, reply, invocation = messageId)
      val hashes = pages(reply).map { it.contentHash() }
      AppDependencies.jobManager.add(GatewayDmScanRefreshJob(messageId, ids, hashes))
    } catch (e: Exception) {
      store.releaseCooldown(messageId)
      throw e
    }
    return true
  }

  fun knownAdminGroups(sender: Recipient): List<GroupRecord> = SignalDatabase.groups.getGroups().use { reader ->
    generateSequence { reader.getNext() }.filter { it.isActive && it.hasV2GroupProperties && it.isAdmin(sender) }.toList()
  }

  fun dmScanReply(context: Context, sender: Recipient, platform: SignalGatewayPlatform): CommandReply {
    val config = requireNotNull(GatewayRuntime.configuration(context))
    val blocklist = BlocklistCache.shared.cached()
    val reports = knownAdminGroups(sender).map { record ->
      val heading = CommandReply(record.title.orEmpty(), emptyList(), emptyList())
      reply(heading, record, blocklist)
    }
    val result = joinReplies(reports)
    val minutes = config.defaults.dmScanMinutes
    val cooldown = platform.template(if (minutes == 0L) "scan_ready" else "scan_wait", mapOf("minutes" to GatewayText(minutes.toString())))
    return platform.template("scan", mapOf(
      "scan_results" to GatewayText(result.text.ifBlank { platform.template("scan_no_groups").text }, result.mentions),
      "cooldown_status" to GatewayText(cooldown.text, cooldown.mentions)
    ))
  }

  /** Check the stored sender's role in this chat, independently of the configured bot admin ACI. */
  fun authorizedGroup(recipient: Recipient, sender: Recipient): GroupRecord? {
    if (!recipient.isPushV2Group) return null
    return SignalDatabase.groups.getGroup(recipient.id).orElse(null)
      ?.takeIf { it.isActive && it.isAdmin(sender) }
  }

  /** The XML response is the heading; membership and blocklist matches are never cached as replies. */
  fun reply(heading: CommandReply, group: GroupRecord, blocklist: Set<String>? = BlocklistCache.shared.cached()): CommandReply {
    val text = StringBuilder(heading.text)
    val mentions = mutableListOf<Mention>()
    fun startLine() {
      if (text.isNotEmpty()) text.append('\n')
    }

    if (blocklist == null) {
      startLine()
      text.append("The ACI-Blocklist cache is not available yet.")
    } else {
      val members = group.requireV2GroupProperties().getMemberRecipients(GroupTable.MemberSet.FULL_MEMBERS_INCLUDING_SELF)
      for (member in members) {
        val aci = member.aci.orElse(null)?.toString() ?: continue
        if (aci !in blocklist) continue
        startLine()
        text.append(aci).append(' ')
        // Signal expands this native mention placeholder to the recipient's @display name.
        mentions += Mention(member.id, text.length, 1)
        text.append('\uFFFC')
      }
      if (mentions.isEmpty()) {
        startLine()
        text.append("No group members were found on the cached ACI-Blocklist.")
      }
    }
    return heading.copy(text = text.toString(), mentions = mentions)
  }

  /** Keep every native mention inline; long-text attachments cannot retain all mention ranges. */
  fun pages(reply: CommandReply): List<CommandReply> {
    val pages = mutableListOf<CommandReply>()
    var offset = 0
    while (offset < reply.text.length) {
      // The outbox trims each body without shifting its ranges. Skip leading whitespace
      // (e.g. the blank line from an empty {admins}) before calculating page offsets.
      while (offset < reply.text.length && reply.text[offset].isWhitespace()) offset++
      if (offset == reply.text.length) break

      val remaining = reply.text.substring(offset)
      val (inline, remainder) = remaining.splitByByteLength(SignalServiceMessageLimits.MAX_INLINE_BODY_SIZE_BYTES)
      val lineBreak = if (remainder != null) inline.lastIndexOf('\n') else -1
      val text = (if (lineBreak > 0) inline.substring(0, lineBreak) else inline).trimEnd()
      val end = offset + text.length
      val styles = reply.styles.mapNotNull { range ->
        val start = maxOf(offset, range.start)
        val length = minOf(end, range.start + range.length) - start
        if (length > 0) range.copy(start = start - offset, length = length) else null
      }
      val mentions = reply.mentions.filter { it.start >= offset && it.start + it.length <= end }
        .map { Mention(it.recipientId, it.start - offset, it.length) }
      pages += reply.copy(text = text, styles = styles, mentions = mentions)
      offset = end
    }
    return pages
  }
}
