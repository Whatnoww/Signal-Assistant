/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gateway

import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.recipients.Recipient

internal sealed interface GatewayCommand {
  data object Status : GatewayCommand
  data object GroupId : GatewayCommand
  data object Question : GatewayCommand
  data class Resend(val target: Mention) : GatewayCommand
  data class Set(val field: String, val value: String?) : GatewayCommand
  data class Throttle(val group: String, val enabled: Boolean) : GatewayCommand
  data class Decide(val approve: Boolean, val target: RecipientId, val number: Long?) : GatewayCommand
  data class Aci(val target: Mention) : GatewayCommand
  data class Cleanup(val target: RecipientId?) : GatewayCommand
  data object BlocklistCleanup : GatewayCommand
  data class BlocklistAdd(val target: RecipientId, val admin: Boolean, val quoted: Boolean = false) : GatewayCommand
  data class Admit(val reviewId: Long) : GatewayCommand

  companion object {
    private val replyDecision = Regex("!(approve|deny)(?: [1-9][0-9]{0,18})?")

    fun replyCandidate(body: String): Boolean =
      body == CleanupCommands.TRIGGER || body == "!blocklist add" ||
        replyDecision.matches(body) && (' ' !in body || body.substringAfter(' ').toLongOrNull() != null)

    /** A reply must resolve to an actual message in this chat. Never fall back to untargeted cleanup. */
    fun parse(message: MessageRecord, mentions: List<Mention>): GatewayCommand {
      val body = message.body
      val quote = (message as? MmsMessageRecord)?.quote ?: return parse(body, mentions)
      require(replyCandidate(body) && mentions.isEmpty())
      require(!message.isOutgoing && !message.isRemoteDelete && !message.isEditMessage && message.latestRevisionId == null)
      require(quote.id > 0 && !quote.isOriginalMissing && quote.groupRecipientId == null)
      val original = requireNotNull(SignalDatabase.messages.getMessageFor(quote.id, quote.author))
      require(original.threadId == message.threadId && !original.isOutgoing && !original.isRemoteDelete && !original.isUpdate)
      val author = Recipient.resolved(original.fromRecipient.id)
      require(!author.isSelf && author.aci.orElse(null)?.isValid == true)
      return when (body) {
        CleanupCommands.TRIGGER -> Cleanup(author.id)
        "!blocklist add" -> BlocklistAdd(author.id, admin = false, quoted = true)
        else -> Decide(body.startsWith("!approve"), author.id, body.substringAfter(' ', "").toLongOrNull())
      }
    }

    fun candidate(body: String): Boolean = listOf("!gateway", "!question", "!groupid", "!approve", "!deny", "!aci", CleanupCommands.TRIGGER, BlocklistCommands.TRIGGER).any { body == it || body.startsWith("$it ") } || body.startsWith("!admin gateway ")

    fun parse(body: String, mentions: List<Mention>): GatewayCommand {
      require(body.length <= 4096 && body == body.trim() && body.none { it.isISOControl() && it != '\n' }) { "Invalid Gateway command." }
      if (body == "!groupid") return GroupId
      if (body == "!question" && mentions.isEmpty()) return Question
      if (body == CleanupCommands.TRIGGER && mentions.isEmpty()) return Cleanup(null)
      if (body == BlocklistCommands.CLEANUP && mentions.isEmpty()) return BlocklistCleanup
      if (body == "!gateway" || body == "!gateway help") return Status
      if (body.startsWith("!gateway mode ")) {
        val mode = GatewayMode.parse(body.removePrefix("!gateway mode "))
        return Set("mode", mode.number.toString())
      }
      val owner = Regex("!admin gateway throttle (\\S+) (enable|disable)").matchEntire(body)
      if (owner != null) return Throttle(owner.groupValues[1], owner.groupValues[2] == "enable")
      if (body.startsWith("!aci ") || body.startsWith("!cleanup ") || body.startsWith("!blocklist add ") || body.startsWith("!gateway resend ")) {
        val target = requireNotNull(mentions.singleOrNull()) { "Use exactly one native Signal mention." }
        require(target.start in body.indices && target.length == body.length - target.start) { "Invalid mention." }
        return when (body.substring(0, target.start)) {
          "!aci " -> Aci(target)
          "!cleanup " -> Cleanup(target.recipientId)
          "!gateway resend " -> Resend(target)
          "!blocklist add " -> BlocklistAdd(target.recipientId, admin = false)
          "!blocklist add admin " -> BlocklistAdd(target.recipientId, admin = true)
          else -> throw IllegalArgumentException("Use one Signal mention as the final argument.")
        }
      }
      if (body.startsWith("!approve ") || body.startsWith("!deny ")) {
        val target = requireNotNull(mentions.singleOrNull()) { "Use exactly one native Signal mention." }
        require(target.start >= 0 && target.length > 0 && target.start + target.length <= body.length) { "Invalid mention." }
        val normalized = body.substring(0, target.start) + "\uFFFC" + body.substring(target.start + target.length)
        val match = requireNotNull(Regex("!(approve|deny) \uFFFC(?: ([1-9][0-9]*))?").matchEntire(normalized)) { "Use !approve @member [number] or !deny @member [number]." }
        val number = match.groupValues[2].takeIf { it.isNotEmpty() }?.let { requireNotNull(it.toLongOrNull()) { "Invalid request number." } }
        return Decide(match.groupValues[1] == "approve", target.recipientId, number)
      }
      if (body == "!gateway admit" || body.startsWith("!gateway admit ")) {
        val match = requireNotNull(Regex("!gateway admit ([1-9][0-9]*)").matchEntire(body)) { "Use !gateway admit <review-id>." }
        return Admit(requireNotNull(match.groupValues[1].toLongOrNull()) { "Invalid review ID." })
      }
      val toggle = Regex("!gateway (?:(admin|deletemedia|isolateusers|mentionadmins) )?(enable|disable)").matchEntire(body)
      if (toggle != null) return Set(toggle.groupValues[1].ifBlank { "enabled" }, if (toggle.groupValues[2] == "enable") "1" else "0")
      val argument = requireNotNull(Regex("!gateway (group|spamtext|minresponsechars|reminder|removal|adminreminder|autodeny) ([\\s\\S]+)").matchEntire(body)) { "Unknown Gateway command." }
      val field = when (argument.groupValues[1]) { "group" -> "groupid"; "reminder" -> "reminderhours"; "removal" -> "removalhours"; "adminreminder" -> "adminreminderhours"; "autodeny" -> "autodenyhours"; else -> argument.groupValues[1] }
      val value = argument.groupValues[2]
      if (field.endsWith("hours") && value != "default") require(value.toLongOrNull()?.let { it in 1L..87600L } == true) { "Specify positive hours or default." }
      if (field == "minresponsechars" && value != "default") require(value.toIntOrNull()?.let { it in 0..4096 } == true) { "Specify 0 to 4096 characters or default." }
      return Set(field, if ((field.endsWith("hours") || field == "minresponsechars") && value == "default") null else value)
    }
  }
}
