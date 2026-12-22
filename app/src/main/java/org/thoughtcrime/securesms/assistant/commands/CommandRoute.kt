/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.commands

import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument

/** Classify incoming and restored commands identically. Permissions are checked against live state by the worker. */
internal enum class CommandRoute {
  GATEWAY, HELP, SCAN, OWNER, XML;

  val usesFastPath: Boolean get() = this == HELP || this == SCAN

  // Group scans run the Gateway cooldown check on the ordinary reply worker before rendering.
  fun useGatewayJob(inGroup: Boolean): Boolean = this == GATEWAY || this == HELP || (this == SCAN && !inGroup)

  companion object {
    val helpAliases = setOf("!help", "!list", "!command", "!commands")

    fun match(body: String?, configured: Boolean = true): CommandRoute? = when {
      body == null -> null
      GroupCommand.candidate(body) -> GATEWAY
      AdminCommands.isCandidate(body) -> OWNER
      !configured -> null
      body in helpAliases -> HELP
      body == GroupScanCommand.TRIGGER -> SCAN
      CommandDocument.isCommandCandidate(body) -> XML
      else -> null
    }
  }
}
