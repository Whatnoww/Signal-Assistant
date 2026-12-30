/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.configuration

import okio.ByteString.Companion.encodeUtf8
import org.thoughtcrime.securesms.database.model.Mention

/** Text and styles are separate so future media attachments need not change command matching/rendering. */
internal data class CommandReply(val text: String, val styles: List<CommandStyleRange>, val linkUpdates: List<CommandLinkUpdate>, val mentions: List<Mention> = emptyList()) {
  fun contentHash(): String {
    val canonicalStyles = styles.sortedWith(compareBy({ it.start }, { it.length }, { it.style.name }))
      .joinToString(";") { "${it.style}:${it.start}:${it.length}" }
    // Preserve hashes in already queued jobs for replies that have no mentions.
    val canonicalMentions = if (mentions.isEmpty()) "" else "\u0000" + mentions.sortedBy { it.start }.joinToString(";") { "${it.recipientId}:${it.start}:${it.length}" }
    return "$text\u0000$canonicalStyles$canonicalMentions".encodeUtf8().sha256().hex()
  }
}
internal data class CommandStyleRange(val style: CommandStyle, val start: Int, val length: Int)
internal enum class CommandStyle {
  BOLD,
  ITALIC,
  STRIKETHROUGH,
  MONOSPACE,
  SPOILER
}

internal fun joinReplies(replies: List<CommandReply>, separator: String = "\n\n"): CommandReply {
  val text = StringBuilder()
  val mentions = mutableListOf<Mention>()
  val styles = mutableListOf<CommandStyleRange>()
  replies.filter { it.text.isNotBlank() }.forEach { reply ->
    if (text.isNotEmpty()) text.append(separator)
    val offset = text.length
    text.append(reply.text)
    mentions += reply.mentions.map { Mention(it.recipientId, it.start + offset, it.length) }
    styles += reply.styles.map { it.copy(start = it.start + offset) }
  }
  return CommandReply(text.toString(), styles, emptyList(), mentions)
}
