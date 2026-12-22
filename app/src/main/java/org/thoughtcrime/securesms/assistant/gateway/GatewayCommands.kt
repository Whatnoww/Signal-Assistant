/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.content.Context
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCommands
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistReports
import org.thoughtcrime.securesms.assistant.commands.AdminCommands
import org.thoughtcrime.securesms.assistant.commands.CommandHelp
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.recipients.Recipient

/** Gateway controls run after the shared command checks. Recheck roles before changing a group or its settings. */
internal class GatewayCommands(
  private val context: Context,
  private val store: GatewayStore,
  private val platform: SignalGatewayPlatform
) {
  fun handle(message: MessageRecord, sender: Recipient, recipient: Recipient, document: CommandDocument, config: GatewayConfiguration) {
    val body = message.body
    val messageId = message.id
    val aci = sender.requireAci().toString()
    val trigger = body.substringBefore(' ')
    if (trigger in setOf("!gateway", "!question", "!approve", "!deny") || body == "!groupid") {
      if (!document.isAvailable(trigger)) return
    }

    val groupId = recipient.groupId.orElse(null)?.takeIf { it.isV2 }?.toString()
    if (body != "!groupid" && !body.startsWith("!admin gateway ") && config.groups[groupId]?.throttle == true) return
    val command = try {
      GroupCommand.parse(message, SignalDatabase.mentions.getMentionsForMessage(messageId))
    } catch (_: IllegalArgumentException) {
      // Only an administrator/owner receives details of a malformed control request.
      if (groupId != null && aci in platform.group(groupId, false).admins || AdminCommands.isAuthorized(BuildConfig.ADMIN_ACI, aci)) {
        dm(sender, messageId, "error", "Invalid Gateway command.")
      }
      return
    }
    if (command is GroupCommand.Throttle) {
      if (AdminCommands.isAuthorized(BuildConfig.ADMIN_ACI, aci)) setThrottle(command, sender, messageId)
      return
    }
    if (groupId == null) return
    if (command != GroupCommand.GroupId && config.groups[groupId]?.throttle == true) return
    if (command == GroupCommand.Question || command is GroupCommand.Resend) {
      if (message.isOutgoing || message.isRemoteDelete || message.isEditMessage) return
      GatewayQuestions(store, platform).request(groupId, aci, message, (command as? GroupCommand.Resend)?.target?.recipientId)
      return
    }
    if (command is GroupCommand.Admit) {
      review(recipient, "admission-error:$messageId") {
        admit(groupId, command.reviewId, aci, message.dateReceived)
      }
      return
    }
    if (command is GroupCommand.Decide) {
      val applicant = Recipient.resolved(command.target).aci.orElse(null)?.toString() ?: return
      val selected = store.requests().filter { it.room == groupId && it.aci == applicant && it.active }
        .let { rows -> if (command.number == null) rows.singleOrNull() else rows.firstOrNull { it.number == command.number } }
      if (selected != null && config.groups[selected.source]?.let(config::isPaused) == true) return
      review(recipient, "decision-error:$messageId") {
        decide(groupId, applicant, command.number, aci, command.approve, message.dateReceived)
      }
      return
    }

    if (aci !in platform.group(groupId, false).admins || aci !in platform.group(groupId, true).admins) return
    try {
      when (command) {
        GroupCommand.GroupId -> {
          val name = platform.group(groupId, false).name
          platform.sendOnce("group-id:$messageId", 0, "groupid", sender, platform.template("groupid", mapOf("group_name" to GatewayText(name), "group_id" to GatewayText(groupId))))
        }
        GroupCommand.Status -> {
          val status = gatewayStatus(config, groupId)
          val controls = CommandHelp.adminReferenceScopes(document)
            .filter { it != "blocklist-admin" || aci in BlocklistCommands.admins(platform, false) }
            .mapNotNull(config.help::get)
          val details = joinReplies(listOf(platform.template("gateway_status", mapOf("gateway_status" to GatewayText(status)))) + controls)
          platform.sendOnce("command:$messageId", 0, "gateway_status", sender, details)
        }
        is GroupCommand.Set -> {
          val changeDescription = updateSetting(command, groupId, aci)
          dm(sender, messageId, "dm_status", changeDescription)
          GatewayWorkJob.recover()
        }
        else -> Unit
      }
    } catch (e: GatewayPausedException) {
      return
    } catch (e: Exception) {
      // Network bodies, tokens and private repository URLs never enter the chat.
      dm(sender, messageId, "error", if (e is IllegalArgumentException) e.message.orEmpty() else "The operation could not be completed; please try again.")
    }
  }

  private fun review(recipient: Recipient, errorKey: String, action: GatewayEngine.() -> Unit) {
    try {
      GatewayEngine(store, platform).action()
    } catch (_: GatewayPausedException) {
      return
    } catch (e: IllegalArgumentException) {
      val error = platform.template("error", mapOf("safe_reason" to GatewayText(e.message.orEmpty())))
      platform.sendOnce(errorKey, 0, "error", recipient, error)
    }
  }

  private fun setThrottle(command: GroupCommand.Throttle, sender: Recipient, messageId: Long) {
    try {
      require(GroupId.parse(command.group).isV2) { "Use the group ID returned by !groupid in a Signal group." }
      val target = platform.group(command.group, false)
      GitHubAutoReply.updateConfiguration(context) { document ->
        GatewayConfiguration.ensureRoom(document, command.group, target.name)
        GatewayConfiguration.set(document, command.group, "throttle", if (command.enabled) "1" else "0")
        true
      }
      dm(sender, messageId, "dm_status", "Gateway ${if (command.enabled) "paused" else "resumed"} for the configured group.")
      GatewayWorkJob.recover()
    } catch (e: Exception) {
      dm(sender, messageId, "error", "The Gateway owner operation could not be completed. Check the group ID and connectivity.")
    }
  }

  private fun updateSetting(command: GroupCommand.Set, groupId: String, aci: String): String {
    var changeDescription = ""
    GitHubAutoReply.updateConfiguration(context) { document ->
      val latest = GatewayConfiguration.parse(document)
      if (command.field in setOf("deletemedia", "isolateusers")) {
        require(latest.groups.values.any { it.destination == groupId }) { "Run !gateway ${command.field} in the configured Gateway group." }
        GatewayConfiguration.ensureRoom(document, groupId, platform.group(groupId, false).name)
      }
      val policy = GatewayConfiguration.parse(document).groups[groupId] ?: error("Group is not configured.")
      if (latest.paused || policy.throttle) throw GatewayPausedException()
      require(aci in platform.group(groupId, true).admins) { "Your administrator role changed." }
      if (command.field == "mode") {
        require(!latest.isRoomOnly(policy)) { "Run !gateway mode 1 or !gateway mode 2 in the source group you administer. Each source sets its own mode." }
      }
      if (command.field == "groupid") {
        val destination = requireNotNull(command.value)
        require(GroupId.parse(destination).isV2) { "Use the group ID returned by !groupid in the Gateway group." }
        require(store.requests().none { it.source == groupId && it.active }) { "Resolve active reviews before changing the Gateway destination." }
        require(destination !in BlocklistReports.groups.ids) { "Reporting groups cannot be Gateway destinations." }
        require(platform.group(destination, true).let { it.active && it.botAdmin && it.canPost && it.canAdd && it.applicantsCanPost }) { "The destination requires bot administration and must allow applicants to send messages." }
        GatewayConfiguration.ensureRoom(document, destination, platform.group(destination, false).name)
      }
      GatewayConfiguration.set(document, groupId, command.field, command.value)
      val updated = GatewayConfiguration.parse(document).groups.getValue(groupId)
      changeDescription = configurationChange(policy, updated, command.field)
      if (updated.enabled) {
        require(updated.destination != groupId || updated.admin) { "Same-group screening requires admin=1. Disable Gateway before switching source administrative actions off." }
        latest.requireWorkflowTemplates()
        require(updated.destination !in BlocklistReports.groups.ids) { "Reporting groups cannot be Gateway destinations." }
        require(platform.group(updated.destination, true).let { it.active && it.botAdmin && it.canPost && it.canAdd && it.applicantsCanPost }) { "Gateway permissions are insufficient; applicants must be able to send messages." }
        GatewayConfiguration.ensureRoom(document, updated.destination, platform.group(updated.destination, false).name)
        val source = platform.group(groupId, true)
        require(source.active && (!updated.admin || source.botAdmin)) { "Source permissions are insufficient." }
      }
      require(aci in platform.group(groupId, true).admins) { "Your administrator role changed." }
      true
    }
    return changeDescription
  }

  private fun gatewayStatus(config: GatewayConfiguration, groupId: String): String {
    val policy = config.groups[groupId]
    val isRoom = config.groups.values.any { it.destination == groupId }
    val room = config.groups[if (isRoom) groupId else policy?.destination]
    return buildList {
      if (policy == null && !isRoom) add("This group is not configured. Add a group entry to the XML. Use <silent>1</silent> to keep it out of public listings.")
      if (policy != null && !config.isRoomOnly(policy)) {
        add("${policy.name}${if (!policy.publiclyListed) " [silent]" else ""} - Gateway ${if (policy.enabled) "enabled" else "disabled"}")
        add("Destination: ${policy.destination.ifBlank { "not configured" }}")
        add("Source actions: ${if (policy.admin) "enabled" else "disabled"}. Mode ${policy.mode.number} - ${policy.mode.description}.")
        add("Minimum answer: ${policy.minimumResponseChars(config.defaults)} non-whitespace characters.")
        add("After screening: remind after ${policy.adminReminderHours ?: config.defaults.adminReminderHours} hours, auto-deny after ${policy.autoDenyHours ?: config.defaults.autoDenyHours} hours (requires source actions).")
      }
      if (isRoom) {
        val sources = config.reviewSources(groupId).filter { it.id != groupId }
        sources.filter { it.admin }.groupBy { it.mode }.forEach { (mode, linked) ->
          add("Mode ${mode.number} (${linked.size} linked ${if (linked.size == 1) "source" else "sources"}) - ${mode.description}.")
        }
        val manual = sources.count { !it.admin }
        if (manual > 0) add("Linked sources requiring manual decisions in Signal: $manual.")
      }
      if (room != null) add("Media deletion in ${room.name}: ${if (room.deleteMedia) "enabled" else "disabled"}. Applicant isolation: ${if (room.isolateUsers) "enabled" else "disabled"}.")
    }.joinToString("\n")
  }

  private fun dm(sender: Recipient, id: Long, template: String, text: String) {
    val values = listOf("gateway_status", "operation_status", "safe_reason").associateWith { GatewayText(text) }
    platform.sendOnce("command:$id", 0, template, sender, platform.template(template, values))
  }

  private fun configurationChange(before: GatewayGroup, after: GatewayGroup, field: String): String {
    fun value(group: GatewayGroup): String = when (field) {
      "enabled" -> if (group.enabled) "enabled" else "disabled"
      "admin" -> if (group.admin) "enabled" else "disabled"
      "mode" -> "${group.mode.number} (${group.mode.description})"
      "deletemedia" -> if (group.deleteMedia) "enabled" else "disabled"
      "isolateusers" -> if (group.isolateUsers) "enabled" else "disabled"
      "minresponsechars" -> group.minResponseChars?.let { "$it non-whitespace characters" } ?: "universal default"
      "mentionadmins" -> if (group.mentionAdmins) "enabled" else "disabled"
      "groupid" -> group.destination.ifBlank { "not configured" }
      "spamtext" -> group.spamText ?: "universal default"
      "reminderhours" -> group.reminderHours?.let { "$it hours" } ?: "universal default"
      "removalhours" -> group.removalHours?.let { "$it hours" } ?: "universal default"
      "adminreminderhours" -> group.adminReminderHours?.let { "$it hours" } ?: "universal default"
      "autodenyhours" -> group.autoDenyHours?.let { "$it hours" } ?: "universal default"
      else -> error("Unsupported Gateway setting")
    }
    val label = when (field) {
      "enabled" -> "Gateway processing"
      "admin" -> "Source administrative actions"
      "mode" -> "Gateway review mode"
      "deletemedia" -> "Media deletion"
      "isolateusers" -> "Applicant message isolation and screening replies to applicants and admins"
      "minresponsechars" -> "Minimum screening response"
      "mentionadmins" -> "Administrator mentions"
      "groupid" -> "Gateway destination"
      "spamtext" -> "Spam question"
      "reminderhours" -> "Reminder period"
      "removalhours" -> "Removal period"
      "adminreminderhours" -> "Administrator reminder period after screening"
      "autodenyhours" -> "Automatic denial period after screening"
      else -> error("Unsupported Gateway setting")
    }
    return "${after.name}\n$label: ${value(before)} → ${value(after)}"
  }
}
