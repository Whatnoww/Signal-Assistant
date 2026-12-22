/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.CommandLinkState
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.recipients.Recipient
import java.util.Optional

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayMediaTest : AssistantIntegrationTest() {
  @Test fun `room admins see media controls before activation and can enable and disable them privately`() {
    val admin = recipients.createRecipient("Room admin", profileSharing = false)
    val source = recipients.createGroup()
    val room = recipients.createGroup(admin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(admin, room.groupId, "!help"))
    runHelpEdits()
    assertTrue(sent.last().body.contains("!gateway deletemedia"))
    val status = privateGatewayStatus(admin, room.groupId, 101)
    assertTrue(status.contains("Media deletion in Gateway review room: disabled"))
    assertTrue(status.contains("!gateway deletemedia"))

    listOf("enable", "disable").forEachIndexed { index, toggle ->
      CommandController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia $toggle", 102L + index * 2))
      val updated = GatewayConfiguration.parse(CommandDocument.parse(xml))
      assertEquals(toggle == "enable", updated.groups.getValue(room.groupId.toString()).deleteMedia)
      assertFalse(updated.groups.getValue(source.groupId.toString()).deleteMedia)
      assertEquals(admin, sent.last().threadRecipient.id)
      assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
      val updatedStatus = privateGatewayStatus(admin, room.groupId, 103L + index * 2)
      assertTrue(updatedStatus.contains("Media deletion in Gateway review room: ${if (toggle == "enable") "enabled" else "disabled"}"))
    }
    update(room.groupId.toString(), "throttle", "1")
    CommandController.handle(context, incoming(admin, room.groupId, "!help", 106))
    runHelpEdits()
    assertFalse(sent.last().body.contains("!gateway deletemedia"))
  }

  @Test fun `media settings require current room administration and the Gateway room context`() {
    val sourceAdmin = recipients.createRecipient("Source admin")
    val source = recipients.createGroup(sourceAdmin)
    val room = recipients.createGroup(sourceAdmin)
    demote(room, sourceAdmin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(sourceAdmin, room.groupId, "!gateway deletemedia enable"))
    verify(exactly = 0) { GitHubAutoReply.updateConfiguration(any(), any()) }
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(sourceAdmin, source.groupId, "!gateway deletemedia enable", 101))
    assertTrue(sent.single().body.contains("in the configured Gateway group"))
    assertFalse(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(source.groupId.toString()).deleteMedia)
  }

  @Test fun `referenced lobby without any configuration entry can create its private media policy`() {
    val admin = recipients.createRecipient("Lobby admin", profileSharing = false)
    val source = recipients.createGroup()
    val room = recipients.createGroup(admin)
    rename(room, "Unlisted lobby")
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    val initial = CommandDocument.parse(xml)
    val universal = initial.document.documentElement.direct("gateway")!!
    universal.removeChild(universal.direct("privategroups")!!)
    xml = initial.toXml()
    assertFalse(GatewayConfiguration.parse(initial).groups.containsKey(room.groupId.toString()))
    acceptConfigurationWrites()

    CommandController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))

    val updated = CommandDocument.parse(xml)
    val policy = GatewayConfiguration.parse(updated).groups.getValue(room.groupId.toString())
    assertTrue(policy.deleteMedia)
    assertFalse(policy.publiclyListed)
    val privateGroups = updated.document.documentElement.direct("gateway")!!.direct("privategroups")!!
    assertEquals(room.groupId.toString(), privateGroups.direct("group")!!.direct("groupid")!!.textContent)
    assertEquals("1", privateGroups.direct("group")!!.direct("silent")!!.textContent)
    assertFalse(updated.render("!groups") { CommandLinkState() }!!.text.contains("Unlisted lobby"))
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
    assertTrue(privateGatewayStatus(admin, room.groupId, 101).contains("Media deletion in Unlisted lobby: enabled"))
  }

  @Test fun `losing the room administrator role during an XML write cannot change media settings`() {
    val admin = recipients.createRecipient("Room admin")
    val source = recipients.createGroup()
    val room = recipients.createGroup(admin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    every { GitHubAutoReply.updateConfiguration(any(), any()) } answers {
      demote(room, admin)
      secondArg<(CommandDocument) -> Boolean>().invoke(CommandDocument.parse(xml))
    }
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))
    assertFalse(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).deleteMedia)
    assertFalse(sent.last().body.contains("configuration updated"))
  }

  @Test fun `media control enabled by command queues deletion only for active applicant attachments`() {
    val admin = recipients.createRecipient("Room admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))
    val media = incoming(applicant, room.groupId, "caption", System.currentTimeMillis(), attachments = listOf(image()))
    observe(media)
    assertEquals(1, jobs.filterIsInstance<AdminDeleteSendJob>().size)
    assertTrue(store.mediaDeleteTracked(media))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia disable", 101))
    val other = incoming(applicant, room.groupId, "another caption", System.currentTimeMillis() + 1, attachments = listOf(image()))
    observe(other)
    assertEquals(1, jobs.filterIsInstance<AdminDeleteSendJob>().size)
    assertFalse(GatewayRuntime.mayDelete(context, media))
  }

  @Test fun `queued prompts remain cancelled after early approval tracking is pruned`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    val prompt = recipients.insertOutgoingMessage(room.recipientId, "Pending question")
    val timestamp = SignalDatabase.messages.getMessageRecord(prompt).dateSent
    val key = "review:${request.id}:prompt:0"
    store.reserveOutgoing(key, request.id, "spam", timestamp)
    store.outgoingInserted(key, prompt)
    store.finish(store.request(request.id)!!, "approved")
    val finished = store.request(request.id)!!
    store.compactFinished(finished)
    store.prune(finished, true, true, true)
    assertNull(store.request(request.id))
    assertFalse(GatewayRuntime.maySend(context, timestamp, room.recipientId.toLong(), prompt))
    assertNull(store.outgoing(key))
  }

  @Test fun `applicant link previews with and without thumbnails are deleted and do not answer screening`() {
    listOf(false, true).forEachIndexed { index, thumbnail ->
      val applicant = recipients.createRecipient("Applicant $index")
      val room = recipients.createGroup(applicant)
      val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
      update(room.groupId.toString(), "deletemedia", "1")
      val preview = LinkPreview("https://example.org/$index", "Example", "Description", 0L, if (thumbnail) Optional.of(image()) else Optional.empty<Attachment>())
      val id = incoming(applicant, room.groupId, "See ${preview.url}", System.currentTimeMillis(), previews = listOf(preview))
      val message = SignalDatabase.messages.getMessageRecord(id).withAttachments() as MmsMessageRecord
      assertTrue(message.slideDeck.slides.isEmpty())
      assertEquals(1, message.linkPreviews.size)
      assertEquals(thumbnail, message.linkPreviews.single().thumbnail.isPresent)

      observe(id)

      assertEquals(index + 1, jobs.filterIsInstance<AdminDeleteSendJob>().size)
      assertTrue(store.mediaDeleteTracked(id))
      assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    }
    assertTrue(sent.isEmpty())
  }

  @Test fun `link-preview deletion respects disabled policy applicant scope and current bot permission`() {
    val applicant = recipients.createRecipient("Applicant")
    val other = recipients.createRecipient("Other member")
    val room = recipients.createGroup(applicant, other)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    val preview = LinkPreview("https://example.org/", "Example", "Description", 0L, Optional.empty<Attachment>())
    observe(incoming(applicant, room.groupId, preview.url, System.currentTimeMillis(), previews = listOf(preview)))
    assertTrue(jobs.filterIsInstance<AdminDeleteSendJob>().isEmpty())
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    update(room.groupId.toString(), "deletemedia", "1")
    observe(incoming(other, room.groupId, preview.url, System.currentTimeMillis() + 1, previews = listOf(preview)))
    demote(room, recipients.self)
    observe(incoming(applicant, room.groupId, preview.url, System.currentTimeMillis() + 2, previews = listOf(preview)))
    assertTrue(jobs.filterIsInstance<AdminDeleteSendJob>().isEmpty())
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
  }

  @Test fun `media deletion catches links without previews and ignores links in quoted text`() {
    val applicant = recipients.createRecipient("Applicant")
    val other = recipients.createRecipient("Other")
    val room = recipients.createGroup(applicant, other)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "deletemedia", "1")
    val now = System.currentTimeMillis()
    val othersLink = incoming(other, room.groupId, "https://example.org/", now - 1000)
    observe(othersLink)
    val posts = listOf("I found this on https://example.org/.", "www.example.net", "Try signal.group/#example", "Here\nexample.com/path")
      .mapIndexed { index, text -> incoming(applicant, room.groupId, text, now + index) }
    posts.forEach { observe(it) }
    assertEquals(posts.size, jobs.filterIsInstance<AdminDeleteSendJob>().size)
    posts.forEach { assertTrue(store.mediaDeleteTracked(it)) }
    assertFalse(store.mediaDeleteTracked(othersLink))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    assertTrue(sent.isEmpty())
    val answer = incoming(applicant, room.groupId, "I enjoy the discussions here.", now + 5, quote = quoteFor(othersLink))
    observe(answer)
    assertEquals(answer, store.request(request.id)!!.data.getLong("replyId"))
    assertFalse(store.mediaDeleteTracked(answer))
    update(room.groupId.toString(), "deletemedia", "0")
    assertFalse(GatewayRuntime.mayDelete(context, posts.first()))
  }

  @Test fun `a plain URL is not accepted when deletion is enabled but Assistant cannot delete it`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "deletemedia", "1")
    demote(room, recipients.self)
    observe(incoming(applicant, room.groupId, "See https://example.org/", System.currentTimeMillis()))
    assertTrue(jobs.none { it is AdminDeleteSendJob })
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
  }

  @Test fun `a plain text URL without a native preview remains a qualifying text response when media deletion is off`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "deletemedia", "0")
    observe(incoming(applicant, room.groupId, "I found the group on https://example.org/", System.currentTimeMillis()))
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
    assertTrue(jobs.filterIsInstance<AdminDeleteSendJob>().isEmpty())
    assertEquals(2, sent.size)
  }
}
