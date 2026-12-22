/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.moderation

import android.app.Application
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class AciLookupIntegrationTest : AssistantIntegrationTest() {
  @Test fun `aci replies only to the current admins in the original group and never pings the subject`() {
    xml = templateFile("commands/commands.template.xml").readText()
    val admin = recipients.createRecipient("Admin")
    val second = recipients.createRecipient("Second")
    val target = recipients.createRecipient("Member Name")
    val group = recipients.createGroup(admin, second, target)
    demote(group, target)
    val aci = Recipient.resolved(target).requireAci()
    val mention = listOf(Mention(target, 5, 1))
    val request = incoming(admin, group.groupId, "!aci \uFFFC", mentions = mention)
    assertTrue(CommandController.handle(context, request))
    val response = sent.single()
    assertEquals(group.recipientId, response.threadRecipient.id)
    assertEquals("Member Name $aci", response.body)
    assertTrue(response.mentions.isEmpty())
    val metadata = audienceOf(response)
    assertEquals(setOf(admin, second), GatewayAudience.targets(context, metadata, response.threadRecipient))
    verify(exactly = 1) { MessageSender.sendAssistantGroupReply(any(), any(), any(), metadata) }
    verify(exactly = 0) { MessageSender.send(any(), any(), any(), any(), any(), any()) }
    demote(group, second)
    assertEquals(setOf(admin), GatewayAudience.targets(context, metadata, response.threadRecipient))
    demote(group, admin)
    assertTrue(GatewayAudience.targets(context, metadata, response.threadRecipient).isEmpty())
  }

  @Test fun `aci prefers a known username and stays admin only in an isolated room`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member Name")
    val room = recipients.createGroup(admin, member)
    demote(room, member)
    configureSource(room)
    update(room.groupId.toString(), "isolateusers", "1")
    SignalDatabase.recipients.setUsername(member, "member.42")
    Recipient.live(member).refresh()
    val request = incoming(admin, room.groupId, "!aci \uFFFC", mentions = listOf(Mention(member, 5, 1)))
    CommandController.handle(context, request)
    val response = sent.single()
    assertEquals("member.42 ${Recipient.resolved(member).requireAci()}", response.body)
    assertEquals(setOf(admin), GatewayAudience.targets(context, audienceOf(response), response.threadRecipient))
  }

  @Test fun `aci fallback mention stays admin only in isolation and respects disabling before delivery`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("")
    val room = recipients.createGroup(admin, member)
    demote(room, member)
    configureSource(room)
    update(room.groupId.toString(), "isolateusers", "1")
    val request = incoming(admin, room.groupId, "!aci \uFFFC", mentions = listOf(Mention(member, 5, 1)))
    assertTrue(GatewayCommandJob(request).also { it.setContext(context) }.run().isSuccess)
    val response = sent.single()
    assertEquals(member, response.mentions.single().recipientId)
    assertEquals("\uFFFC ${Recipient.resolved(member).requireAci()}", response.body)
    val metadata = audienceOf(response)
    assertEquals(setOf(admin), GatewayAudience.targets(context, metadata, response.threadRecipient))
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!aci", false)
    xml = document.toXml()
    assertTrue(GatewayAudience.targets(context, metadata, response.threadRecipient).isEmpty())
  }

  @Test fun `aci ignores unprivileged senders DMs fabricated mentions outsiders and disabled commands`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val outsider = recipients.createRecipient("Outsider")
    val group = recipients.createGroup(admin, member)
    demote(group, member)
    val mention = listOf(Mention(member, 5, 1))
    CommandController.handle(context, incoming(member, group.groupId, "!aci \uFFFC", mentions = mention))
    CommandController.handle(context, incoming(admin, null, "!aci \uFFFC", 101, mentions = mention))
    CommandController.handle(context, incoming(admin, group.groupId, "!aci @Member", 102))
    CommandController.handle(context, incoming(admin, group.groupId, "!aci \uFFFC", 103, mentions = listOf(Mention(outsider, 5, 1))))
    val doc = CommandDocument.parse(xml)
    doc.setCommandsActive("!aci", false)
    xml = doc.toXml()
    CommandController.handle(context, incoming(admin, group.groupId, "!aci \uFFFC", 104, mentions = mention))
    assertTrue(sent.isEmpty())
  }
}
