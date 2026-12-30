/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup
import org.thoughtcrime.securesms.assistant.configuration.GatewayMode
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.configuration.joinReplies

/** Private !gateway and !gateway help share the same layout and already authorized help sections. */
internal class GatewayStatus(private val config: GatewayConfiguration) {
  fun render(groupId: String, layout: CommandReply, controls: List<CommandReply>): CommandReply {
    val wrapper = template("gateway_status", "{gateway_status}")
    val status = gatewayReply(wrapper, mapOf("gateway_status" to GatewayText(details(groupId))))
    // Older commands used a dummy response solely to switch this family on or off.
    if (layout.text.isBlank() || layout.text == "Gateway controls") {
      return joinReplies(listOf(status) + controls)
    }
    return gatewayReply(layout, mapOf("gateway_status" to GatewayText(status), "gateway_help" to GatewayText(joinReplies(controls))))
  }

  private fun details(groupId: String): CommandReply {
    val policy = config.groups[groupId]
    val isRoom = config.groups.values.any { it.destination == groupId }
    val room = config.groups[if (isRoom) groupId else policy?.destination]
    val sections = buildList {
      if (policy == null && !isRoom) {
        add(template("gateway_status_unconfigured", "This group is not configured. Add a group entry to the XML. Use <silent>1</silent> to keep it out of public listings."))
      }
      if (policy != null && !config.isRoomOnly(policy)) add(sourceStatus(policy))
      if (isRoom) {
        val sources = config.reviewSources(groupId).filter { it.id != groupId }
        sources.filter { it.admin }.groupBy { it.mode }.forEach { (mode, linked) ->
          val line = if (linked.size == 1) {
            template("gateway_status_linked_source", "Mode {mode} ({count} linked source) - {mode_description}.")
          } else {
            template("gateway_status_linked_sources", "Mode {mode} ({count} linked sources) - {mode_description}.")
          }
          add(gatewayReply(line, modeFields(mode) + ("count" to GatewayText(linked.size.toString()))))
        }
        val manual = sources.count { !it.admin }
        if (manual > 0) {
          val line = template("gateway_status_manual", "Linked sources requiring manual decisions in Signal: {count}.")
          add(gatewayReply(line, mapOf("count" to GatewayText(manual.toString()))))
        }
      }
      if (room != null) {
        val line = template("gateway_status_room", "Media deletion in {room_name}: {delete_media}. Applicant isolation: {isolate_users}.")
        add(gatewayReply(line, mapOf(
          "room_name" to GatewayText(room.name),
          "delete_media" to enabled(room.deleteMedia),
          "isolate_users" to enabled(room.isolateUsers)
        )))
      }
    }
    return joinReplies(sections, separator = "\n")
  }

  private fun sourceStatus(source: GatewayGroup): CommandReply {
    val sourceTemplate = template("gateway_status_source", """
      {source_name}{silent} - Gateway {gateway_enabled}
      Destination: {destination}
      Source actions: {source_actions}. Mode {mode} - {mode_description}.
      Minimum answer: {min_response_chars} non-whitespace characters.
      After screening: remind after {admin_reminder_hours} hours, auto-deny after {auto_deny_hours} hours (requires source actions).
    """.trimIndent())
    return gatewayReply(sourceTemplate, modeFields(source.mode) + mapOf(
      "source_name" to GatewayText(source.name),
      "silent" to if (source.publiclyListed) GatewayText("") else GatewayText(template("gateway_status_silent", " [silent]")),
      "gateway_enabled" to enabled(source.enabled),
      "destination" to if (source.destination.isBlank()) GatewayText(template("gateway_status_no_destination", "not configured")) else GatewayText(source.destination),
      "source_actions" to enabled(source.admin),
      "min_response_chars" to GatewayText(source.minimumResponseChars(config.defaults).toString()),
      "admin_reminder_hours" to GatewayText((source.adminReminderHours ?: config.defaults.adminReminderHours).toString()),
      "auto_deny_hours" to GatewayText((source.autoDenyHours ?: config.defaults.autoDenyHours).toString())
    ))
  }

  private fun modeFields(mode: GatewayMode) = mapOf(
    "mode" to GatewayText(mode.number.toString()),
    "mode_description" to GatewayText(template("gateway_status_mode_${mode.number}", mode.description))
  )

  private fun enabled(value: Boolean): GatewayText = GatewayText(
    if (value) template("gateway_status_enabled", "enabled") else template("gateway_status_disabled", "disabled")
  )

  private fun template(id: String, fallback: String) = config.messages[id] ?: CommandReply(fallback, emptyList(), emptyList())
}
