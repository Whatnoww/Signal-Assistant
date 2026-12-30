/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.commands

import android.app.Application
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.github.CommandsSnapshot
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobs.PushGroupSendJob
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class CommandHelpIntegrationTest : AssistantIntegrationTest() {
  @Test fun `groupid DM preserves existing and noncontact states without group acknowledgement`() {
    listOf(false, true).forEach { contact ->
      val admin = recipients.createRecipient("Admin", profileSharing = contact)
      val group = recipients.createGroup(admin)
      val id = incoming(admin, group.groupId, "!groupid")
      val before = sent.size
      assertTrue(CommandController.handle(context, id))
      assertEquals(before + 1, sent.size)
      assertEquals(admin, sent.last().threadRecipient.id)
      assertTrue(sent.last().body.contains(group.groupId.toString()))
      assertEquals(contact, Recipient.resolved(admin).fresh().isProfileSharing)
    }
  }

  @Test fun `notification query excludes ordinary unread messages before loading notification state`() {
    val sender = recipients.createRecipient("Sender")
    incoming(sender, body = "ordinary message")
    val command = incoming(sender, body = "!help", timestamp = 101)
    SignalDatabase.messages.getMessagesForNotificationState(emptyList()).use { cursor ->
      assertEquals(1, cursor.count)
      assertTrue(cursor.moveToFirst())
      assertEquals(command, cursor.getLong(cursor.getColumnIndexOrThrow("_id")))
    }
  }

  @Test fun `invalid destination IDs reply privately without changing configuration`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    acceptConfigurationWrites()
    val original = xml
    listOf("invalid", "__signal_group__v2__!zz", "__signal_group__v2__!00", "__textsecure_group__!" + "00".repeat(16)).forEachIndexed { index, destination ->
      assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!gateway group $destination", 100L + index)))
      assertEquals(original, xml)
      assertEquals(admin, sent.last().threadRecipient.id)
    }
    assertEquals(4, sent.size)
  }

  @Test fun `groupid from ordinary member is silent`() {
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(member)
    demote(group, member)
    CommandController.handle(context, incoming(member, group.groupId, "!groupid"))
    assertTrue(sent.isEmpty())
  }

  @Test fun `gateway in an unconfigured group returns a private setup response`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    val group = recipients.createGroup(admin)
    val status = privateGatewayStatus(admin, group.groupId, 100)
    assertTrue(status.contains("not configured"))
    assertTrue(status.contains("<silent>1</silent>"))
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
  }

  @Test fun `gateway aliases use the private XML layout and preserve native styles inside the status`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val source = recipients.createGroup(admin, member)
    demote(source, member)
    configureSource(source)
    xml = xml.replace("<text>{gateway_status}<br/><br/>{gateway_help}</text>", "<text>🔎 <b>Details</b><br/>{gateway_status}</text>")
      .replace("{source_name}{silent} - Gateway {gateway_enabled}", "<i>{source_name}</i> / {gateway_enabled}")
      .replace("<text>disabled</text>", "<text>off</text>")
      .replace("Only source admins can approve or deny</text>", "Source review</text>")
      .replace("Media deletion in {room_name}: {delete_media}. Applicant isolation: {isolate_users}.", "Room {room_name} / {delete_media} / {isolate_users}")
      .replace("<description>Signal Community</description>", "<description>Club 🙂 {gateway_help}</description>")

    CommandController.handle(context, incoming(member, source.groupId, "!gateway", 99))
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway", 100))
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway help", 101))
    assertEquals(2, sent.size)
    assertEquals(sent.first().body, sent.last().body)
    for (message in sent) {
      assertEquals(admin, message.threadRecipient.id)
      assertTrue(message.body.startsWith("🔎 Details\nClub 🙂 {gateway_help} / off"))
      assertTrue(message.body.contains("Mode 1 - Source review."))
      assertTrue(message.body.endsWith("Room Gateway review room / off / off"))
      assertFalse(message.body.contains("!approve"))
      val ranges = message.bodyRanges!!.ranges
      fun styled(style: BodyRangeList.BodyRange.Style): String {
        val range = ranges.single { it.style == style }
        return message.body.substring(range.start, range.start + range.length)
      }
      assertEquals("Details", styled(BodyRangeList.BodyRange.Style.BOLD))
      assertEquals("Club 🙂 {gateway_help}", styled(BodyRangeList.BodyRange.Style.ITALIC))
    }
  }

  @Test fun `room status uses customized counts for active linked sources by mode and manual decisions`() {
    val admin = recipients.createRecipient("Admin")
    val room = recipients.createGroup(admin)
    fun source(id: String, mode: Int, admin: Int = 1, enabled: Int = 1) = """
      <group><groupid>$id</groupid><gateway>
        <groupid>${room.groupId}</groupid><enabled>$enabled</enabled><admin>$admin</admin><mode>$mode</mode>
      </gateway></group>
    """
    val sources = source("a", 1) + source("b", 2) + source("c", 2) + source("d", 1, admin = 0) + source("e", 1, enabled = 0)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
      .replace("</privategroups>", "$sources</privategroups>")
      .replace("<text>{gateway_status}<br/><br/>{gateway_help}</text>", "<text>{gateway_status}</text>")
      .replace("Mode {mode} ({count} linked source) - {mode_description}.", "One in mode {mode}")
      .replace("Mode {mode} ({count} linked sources) - {mode_description}.", "{count} in mode {mode}")
      .replace("Linked sources requiring manual decisions in Signal: {count}.", "Manual {count}")

    val status = privateGatewayStatus(admin, room.groupId, 100)
    assertEquals(listOf("One in mode 1", "2 in mode 2", "Manual 1"), status.lines().take(3))
    assertFalse(status.contains("Source actions"))
  }

  @Test fun `older gateway XML retains the status wrapper and authorized command guide`() {
    val admin = recipients.createRecipient("Admin")
    val source = recipients.createGroup(admin)
    configureSource(source)
    xml = xml.replace("<text>{gateway_status}<br/><br/>{gateway_help}</text>", "<text>Gateway controls</text>")
      .replace(Regex("""<message id="gateway_status_[^"]+">[\s\S]*?</message>"""), "")
      .replace("<text>{gateway_status}</text>", "<text>Existing wrapper<br/>{gateway_status}</text>")
    val message = privateGatewayStatus(admin, source.groupId, 100)
    assertTrue(message.startsWith("Existing wrapper\nSignal Community - Gateway disabled"))
    assertTrue(message.contains("Mode 1 - Only source admins can approve or deny."))
    assertTrue(message.contains("Media deletion in Gateway review room: disabled."))
    assertTrue(message.contains("!gateway help"))
    assertFalse(message.contains("Gateway controls"))
  }

  @Test fun `silent source administrators can read status and change ordinary Gateway settings`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    val group = recipients.createGroup(admin)
    configureSource(group)
    val document = CommandDocument.parse(xml)
    val source = document.document.getElementsByTagName("group").let { nodes ->
      (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }.single { it.direct("groupid")?.textContent == group.groupId.toString() }
    }
    (source.direct("silent") ?: document.document.createElement("silent").also(source::appendChild)).textContent = "1"
    xml = document.toXml()
    every { GitHubAutoReply.updateConfiguration(any(), any()) } answers {
      val latest = CommandDocument.parse(xml)
      secondArg<(CommandDocument) -> Boolean>().invoke(latest)
      xml = latest.toXml()
    }
    assertTrue(privateGatewayStatus(admin, group.groupId, 100).contains("[silent]"))
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!gateway mentionadmins disable", 101)))
    val configuration = GatewayConfiguration.parse(CommandDocument.parse(xml))
    assertFalse(configuration.groups.getValue(group.groupId.toString()).publiclyListed)
    assertFalse(configuration.groups.getValue(group.groupId.toString()).mentionAdmins)
    assertEquals(admin, sent.last().threadRecipient.id)
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
  }

  @Test fun `help uses current group scope and hides throttled Gateway controls`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    configureSource(group)
    demote(group, member)
    CommandController.handle(context, incoming(member, group.groupId, "!help"))
    assertFalse(sent.last().body.contains("Gateway source controls"))
    assertFalse(sent.last().body.contains("!scan"))
    assertFalse(sent.last().body.contains("!aci"))
    assertFalse(sent.last().body.contains("!cleanup"))
    CommandController.handle(context, incoming(admin, group.groupId, "!help", 101))
    runHelpEdits()
    assertTrue(sent.last().body.contains("Gateway source controls"))
    assertTrue(sent.last().body.contains("!scan"))
    assertTrue(sent.last().body.contains("!aci @user"))
    assertTrue(sent.last().body.contains("!cleanup @user"))
    update(group.groupId.toString(), "throttle", "1")
    CommandController.handle(context, incoming(admin, group.groupId, "!help", 102))
    runHelpEdits()
    assertFalse(sent.last().body.contains("Gateway source controls"))
    assertTrue(sent.last().body.contains("!scan"))
  }

  @Test fun `malformed throttled Gateway configuration command stays silent`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    CommandController.handle(context, incoming(admin, group.groupId, "!gateway unknown"))
    assertTrue(sent.isEmpty())
  }

  @Test fun `published configuration parsing is reused only for the same accepted revision`() {
    val first = CommandsSnapshot(xml, "performance-test-first", null)
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } returns first
    val cached = GatewayRuntime.configuration(context)
    assertSame(cached, GatewayRuntime.configuration(context))
    val next = CommandsSnapshot(xml.replace("<paused>0</paused>", "<paused>1</paused>"), "performance-test-next", null)
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } returns next
    assertTrue(GatewayRuntime.configuration(context)!!.paused)
    assertNotSame(cached, GatewayRuntime.configuration(context))
  }

  @Test fun `gateway help privately lists described commands across contexts and respects disabled families`() {
    val admin = recipients.createRecipient("Admin")
    val source = recipients.createGroup(admin)
    configureSource(source)
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway help"))
    assertTrue(sent.all { it.threadRecipient.id == admin })
    val reference = sent.joinToString("\n") { it.body }
    assertTrue(reference.contains("Mode 1"))
    assertFalse(reference.contains('\u2014'))
    listOf("!groupid", "!scan", "!aci @user", "!approve @user", "!deny @user", "!gateway -", "!gateway help", "!gateway enable", "!gateway group",
      "!gateway admin ", "!gateway mode 1", "!gateway mode 2", "!gateway spamtext", "!gateway mentionadmins", "!gateway minresponsechars",
      "!gateway reminder", "!gateway removal", "!gateway adminreminder", "!gateway autodeny", "!gateway deletemedia",
      "!gateway isolateusers", "!gateway resend @user", "!gateway admit", "!cleanup -", "!cleanup @user", "!blocklist cleanup").forEach { command ->
      assertTrue("Missing description of $command", reference.lines().any { command in it && it.substringAfter(" - ", "").isNotBlank() })
    }
    assertFalse(reference.contains("!admin"))
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!deny", false)
    document.setCommandsActive("!scan", false)
    document.setCommandsActive("!aci", false)
    document.setCommandsActive("!cleanup", false)
    xml = document.toXml()
    sent.clear()
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway", 101))
    assertTrue(sent.any { it.body.contains("!approve") })
    assertFalse(sent.any { it.body.contains("!deny") || it.body.contains("!scan") || it.body.contains("!aci") || it.body.contains("!cleanup") })
    assertFalse(sent.any { it.body.contains("!blocklist cleanup") })
  }

  @Test fun `review help works without pending requests and grants room admins both commands in mode two`() {
    val admin = recipients.createRecipient("Source admin")
    val reviewer = recipients.createRecipient("Room admin")
    val member = recipients.createRecipient("Member")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(reviewer, admin, member)
    demote(room, admin)
    demote(room, member)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    configureSource(source)
    val id = source.groupId.toString()
    update(id, "admin", "1")
    update(id, "enabled", "1")
    fun targets(edit: OutgoingMessage): Set<RecipientId> {
      val native = SignalDatabase.messages.getMessageFor(edit.sentTimeMillis, Recipient.self().id)!!
      return GatewayAudience.targets(context, GatewayAudience.metadata(context, native.id), edit.threadRecipient)
    }
    CommandController.handle(context, incoming(member, room.groupId, "!help"))
    runHelpEdits()
    assertFalse(sent.first().body.contains("!approve"))
    assertEquals(setOf(admin), targets(sent.single { it.body.contains("!deny") && it.body.contains("!approve") }))
    assertFalse(sent.single { it.body.contains("!gateway deletemedia") }.body.contains("!approve"))
    update(id, "mode", "2")
    sent.clear()
    CommandController.handle(context, incoming(member, room.groupId, "!commands", 101))
    runHelpEdits()
    val edit = sent.single { it.body.contains("!gateway deletemedia") }
    assertTrue(edit.body.contains("!approve"))
    assertTrue(edit.body.contains("!deny"))
    assertFalse(edit.body.contains("!gateway mode"))
    assertEquals(setOf(reviewer), targets(edit))
    update(id, "mode", "1")
    assertTrue(targets(edit).isEmpty())
  }

  @Test fun `help is public first and its admin edit has a durable recipient cap and public edit target`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    configureSource(group)
    demote(group, member)
    CommandController.handle(context, incoming(member, group.groupId, "!help"))
    val public = sent.single()
    assertFalse(public.body.contains("!gateway"))
    assertFalse(public.body.contains("!admin"))
    runHelpEdits()
    val edit = sent.last()
    assertTrue(edit.body.contains("!gateway"))
    assertFalse(edit.body.contains("!admin"))
    val message = SignalDatabase.messages.getMessageFor(edit.sentTimeMillis, Recipient.self().id)!!
    GatewayAudience.prepareReceipts(context, message.id)
    val metadata = GatewayAudience.metadata(context, message.id)
    assertEquals(public.sentTimeMillis, GatewayAudience.editTarget(metadata, 999))
    assertEquals(setOf(admin), GatewayAudience.targets(context, metadata, Recipient.resolved(group.recipientId)))
    assertEquals(setOf(admin), SignalDatabase.groupReceipts.getGroupReceiptInfo(message.id).map { it.recipientId }.toSet())
    store.confirmOutgoing(edit.sentTimeMillis, System.currentTimeMillis())
    assertEquals(metadata, GatewayAudience.metadata(context, message.id))
    val native = org.thoughtcrime.securesms.jobs.PushGroupSendJob(message.id, group.recipientId, emptySet(), false, false, metadata)
    val restored = org.thoughtcrime.securesms.jobs.PushGroupSendJob.Factory().create(native.parameters, native.serialize())
    assertEquals(metadata, JsonJobData.deserialize(restored.serialize()).getString("assistant_audience"))
    demote(group, admin)
    assertTrue(GatewayAudience.targets(context, metadata, Recipient.resolved(group.recipientId)).isEmpty())
  }

  @Test fun `scan audiences exclude members and never expand when a new administrator appears`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    demote(group, member)
    val initial = SignalDatabase.groups.requireGroup(group.groupId)
    val audience = GatewayAudience.scan(initial)
    assertEquals(setOf(Recipient.resolved(admin).requireAci().toString()), audience.acis)
    val state = initial.requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, state.copy(members = state.members.map { it.copy(role = Member.Role.ADMINISTRATOR) }), null)
    assertEquals(setOf(admin), GatewayAudience.targets(context, audience.encode(), Recipient.resolved(group.recipientId)))
    assertTrue(GatewayAudience.targets(context, audience.copy(acis = emptySet()).encode(), Recipient.resolved(group.recipientId)).isEmpty())
  }

  @Test fun `owner edit references the public help base even when the owner did not receive the admin edit`() {
    val admin = recipients.createRecipient("Admin")
    val owner = recipients.createRecipient("Owner")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, owner, member)
    configureSource(group)
    demote(group, member); demote(group, owner)
    val ownerAci = Recipient.resolved(owner).requireAci().toString()
    mockkObject(AdminCommands.Companion)
    try {
      every { AdminCommands.isAuthorized(any(), ownerAci) } returns true
      CommandController.handle(context, incoming(member, group.groupId, "!help"))
      val public = sent.single()
      runHelpEdits()
      assertTrue(sent.size > 3)
      val adminMessage = SignalDatabase.messages.getMessageFor(sent[1].sentTimeMillis, Recipient.self().id)!!
      val ownerMessage = SignalDatabase.messages.getMessageFor(sent[2].sentTimeMillis, Recipient.self().id)!!
      val metadata = GatewayAudience.metadata(context, ownerMessage.id)
      val ownerHelp = sent.drop(2).joinToString("\n") { page ->
        val native = SignalDatabase.messages.getMessageFor(page.sentTimeMillis, Recipient.self().id)!!
        val cap = GatewayAudience.metadata(context, native.id)
        assertEquals(setOf(owner), GatewayAudience.targets(context, cap, Recipient.resolved(group.recipientId)))
        if (native.id != ownerMessage.id) {
          assertEquals(0L, page.messageToEdit)
          assertEquals(0L, GatewayAudience.editTarget(cap, 0))
        }
        assertTrue(page.attachments.isEmpty())
        page.body
      }
      listOf(
        "!admin disable all", "!admin enable all", "!admin disable <trigger>", "!admin enable <trigger>",
        "!admin group category create <category>", "!admin gateway throttle <groupID> enable", "!admin gateway throttle <groupID> disable",
        "!admin group status", "!admin group enable autoupdate <description>", "!admin group disable autoupdate",
        "!admin group add <category> <name>", "!admin group move <category>"
      ).forEach { command -> assertTrue("Owner group help is missing $command", ownerHelp.contains(command)) }
      assertFalse(sent[0].body.contains("!admin"))
      assertFalse(sent[1].body.contains("!admin"))
      assertTrue(ownerHelp.contains("!admin group add \"Live Music\" My group"))
      // Native outbox reconstruction links to the preceding local revision. The
      // restricted wire edit deliberately targets the public timestamp instead.
      assertEquals(adminMessage.id, SignalDatabase.messages.getOutgoingMessage(ownerMessage.id).messageToEdit)
      assertEquals(public.sentTimeMillis, GatewayAudience.editTarget(metadata, adminMessage.dateSent))
    } finally { unmockkObject(AdminCommands.Companion) }
  }

  @Test fun `owner DM help includes all global controls and omits controls requiring a group`() {
    val owner = recipients.createRecipient("Owner")
    val ownerAci = Recipient.resolved(owner).requireAci().toString()
    mockkObject(AdminCommands.Companion)
    try {
      every { AdminCommands.isAuthorized(any(), ownerAci) } returns true
      CommandRoute.helpAliases.forEachIndexed { index, alias ->
        CommandController.handle(context, incoming(owner, body = alias, timestamp = 100L + index))
        val reply = sent.last().body
        listOf(
          "!admin disable all", "!admin enable all", "!admin disable <trigger>", "!admin enable <trigger>",
          "!admin group category create <category>", "!admin gateway throttle <groupID> enable", "!admin gateway throttle <groupID> disable"
        ).forEach { command -> assertTrue("Owner DM $alias is missing $command", reply.contains(command)) }
        listOf("!admin group status", "!admin group enable autoupdate", "!admin group disable autoupdate", "!admin group add", "!admin group move")
          .forEach { command -> assertFalse("Owner DM $alias shows group-only command $command", reply.contains(command)) }
        assertEquals(owner, sent.last().threadRecipient.id)
      }
      val member = recipients.createRecipient("Member")
      CommandController.handle(context, incoming(member, body = "!help"))
      assertFalse(sent.last().body.contains("!admin"))
    } finally { unmockkObject(AdminCommands.Companion) }
  }

  @Test fun `Gateway change confirmations describe the accepted setting and preserve multiline spam text`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(admin, group.groupId, "!gateway mentionadmins disable"))
    assertTrue(sent.last().body.contains("Administrator mentions: enabled → disabled"))
    CommandController.handle(context, incoming(admin, group.groupId, "!gateway spamtext First line\nSecond line <&>", 101))
    assertTrue(sent.last().body.contains("Spam question: Please tell us briefly why you would like to join this group. → First line\nSecond line <&>"))
    assertEquals("First line\nSecond line <&>", GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(group.groupId.toString()).spamText)
  }
}
