/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRouteTest {
  @Test fun `DM and group scans share the same command but run on different workers`() {
    val scan = requireNotNull(CommandRoute.match("!scan"))
    assertEquals(CommandRoute.SCAN, scan)
    assertTrue(scan.useGatewayJob(inGroup = false))
    assertFalse(scan.useGatewayJob(inGroup = true))
    assertTrue(scan.usesFastPath)
  }

  @Test fun `each help alias uses the fast worker in both DMs and groups`() {
    for (alias in listOf("!help", "!list", "!command", "!commands")) {
      val route = requireNotNull(CommandRoute.match(alias))
      assertEquals(CommandRoute.HELP, route)
      assertTrue(route.useGatewayJob(inGroup = false))
      assertTrue(route.useGatewayJob(inGroup = true))
      assertTrue(route.usesFastPath)
    }
  }

  @Test fun `gateway owner controls take precedence over general owner commands`() {
    val special = listOf("!admin gateway throttle id enable", "!question", "!approve 2", "!cleanup", "!blocklist cleanup", "!blocklist add")
    for (body in special) {
      val route = requireNotNull(CommandRoute.match(body))
      assertEquals(body, CommandRoute.GATEWAY, route)
      assertTrue(route.useGatewayJob(inGroup = true))
      assertFalse(route.usesFastPath)
    }
    assertEquals(CommandRoute.OWNER, CommandRoute.match("!admin group move Music"))
    assertEquals(CommandRoute.XML, CommandRoute.match("!groups 2"))
    assertEquals(CommandRoute.XML, CommandRoute.match("#links"))
  }

  @Test fun `missing repository configuration leaves recovery and native command handling available`() {
    assertEquals(CommandRoute.OWNER, CommandRoute.match("!admin enable all", configured = false))
    assertEquals(CommandRoute.GATEWAY, CommandRoute.match("!cleanup", configured = false))
    for (input in listOf("!scan", "!help", "!groups", "#links")) {
      assertNull(CommandRoute.match(input, configured = false))
    }
    for (input in listOf(null, "plain text", "", "!help ", "!scan\n")) {
      assertNull(CommandRoute.match(input))
    }
  }
}
