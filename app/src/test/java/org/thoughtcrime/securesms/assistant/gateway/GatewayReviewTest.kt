/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import io.mockk.mockkStatic
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayMode
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.configuration.directChildren
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayReviewTest : AssistantIntegrationTest() {
  @Test fun `notification mentions only enabled source admins and uses native applicants in decision commands`() {
    val firstAdmin = recipients.createRecipient("First admin")
    val secondAdmin = recipients.createRecipient("Second admin")
    val applicant = recipients.createRecipient("Applicant")
    val first = recipients.createGroup(firstAdmin)
    val second = recipients.createGroup(secondAdmin)
    val room = recipients.createGroup(firstAdmin, secondAdmin, applicant)
    configureSource(first)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    update(first.groupId.toString(), "admin", "1"); update(first.groupId.toString(), "enabled", "1")
    val document = CommandDocument.parse(xml)
    GatewayConfiguration.ensureRoom(document, second.groupId.toString(), "Second source")
    GatewayConfiguration.set(document, second.groupId.toString(), "groupid", room.groupId.toString())
    GatewayConfiguration.set(document, second.groupId.toString(), "admin", "1")
    GatewayConfiguration.set(document, second.groupId.toString(), "enabled", "1")
    xml = document.toXml()
    val config = GatewayConfiguration.parse(document)
    val aci = Recipient.resolved(applicant).requireAci().toString()
    repeat(3) { index ->
      val unrelated = recipients.createRecipient("Unrelated $index")
      store.intake(config.groups.getValue(first.groupId.toString()), Recipient.resolved(unrelated).requireAci().toString(), 1, config.defaults, 100)
    }
    val rows = listOf(first, second).map {
      val row = store.intake(config.groups.getValue(it.groupId.toString()), aci, 1, config.defaults, 100)
      store.save(row, row.transition(GatewayPhase.WAITING_FOR_DECISION))
      store.request(row.id)!!
    }
    val replyId = incoming(applicant, room.groupId, "I want to join", 150)
    SignalGatewayPlatform(context, store).notify(rows, replyId)
    val notification = sent.single()
    assertTrue(notification.mentions.any { it.recipientId == firstAdmin })
    assertFalse(notification.mentions.any { it.recipientId == secondAdmin || it.recipientId == recipients.self })
    assertTrue(notification.mentions.count { it.recipientId == applicant } >= 5)
    assertFalse(notification.body.contains("@applicant"))
    assertTrue(notification.body.contains("1 → Signal Community"))
    assertTrue(notification.body.contains("2 → Second source"))
    assertTrue(notification.body.contains("!approve \uFFFC 1"))
    assertTrue(notification.body.contains("!deny \uFFFC 2"))
    assertFalse(notification.body.contains("!approve \uFFFC ${rows.first().id}"))
    assertEquals(150L, notification.outgoingQuote!!.id)
    val native = SignalDatabase.messages.getMessageFor(notification.sentTimeMillis, Recipient.self().id)!!
    val metadata = GatewayAudience.metadata(context, native.id)
    assertTrue(metadata.isNotEmpty())
    assertEquals(rows.first().id to "administrator_notification", store.outgoingRequest(notification.sentTimeMillis))
    assertEquals(setOf(firstAdmin, secondAdmin), GatewayAudience.targets(context, metadata, notification.threadRecipient))
    update(room.groupId.toString(), "isolateusers", "1")
    SignalGatewayPlatform(context, store).notify(rows, incoming(applicant, room.groupId, "Another answer", 151))
    val isolated = sent.last()
    assertEquals(setOf(firstAdmin, secondAdmin), GatewayAudience.targets(context, audienceOf(isolated), isolated.threadRecipient))
    demote(first, firstAdmin)
    assertEquals(setOf(secondAdmin), GatewayAudience.targets(context, audienceOf(isolated), isolated.threadRecipient))
    assertEquals(setOf(secondAdmin), GatewayAudience.targets(context, metadata, notification.threadRecipient))
    update(second.groupId.toString(), "enabled", "0")
    assertTrue(GatewayAudience.targets(context, metadata, notification.threadRecipient).isEmpty())
  }

  @Test fun `review summaries look up full membership only in publicly listed groups`() {
    val applicant = recipients.createRecipient("Applicant")
    val reviewer = recipients.createRecipient("Reviewer")
    val public = recipients.createGroup(applicant)
    val silent = recipients.createGroup(applicant)
    val source = recipients.createGroup(reviewer)
    val room = recipients.createGroup(reviewer, applicant)
    configureSource(public)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_SILENT_SOURCE_ID_HEX", silent.groupId.toString())
    waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    observe(incoming(applicant, room.groupId, "I would like to join"))
    val notice = sent.single { it.body.contains("!approve") }
    assertTrue(notice.body.contains("• Signal Community"))
    assertFalse(notice.body.contains("Unlisted source group"))
    assertFalse(notice.body.contains("• Source"))
  }

  @Test fun `screening notices and reminders display the applicant after saving with no admin mentions`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin, applicant)
    val now = System.currentTimeMillis()
    val request = waitingForResponse(source, room, applicant, now - 20000)
    update(request.source, "mentionadmins", "0")
    val answer = incoming(applicant, room.groupId, "I want to join", now - 1000)
    store.satisfy(request.room, request.aci, answer, now)
    val review = store.request(request.id)!!
    val platform = SignalGatewayPlatform(context, store)
    platform.notify(listOf(review), answer)
    platform.send(review, "admin-reminder", "administrator_reminder", mapOf("remaining_hours" to "60"), answer)

    assertEquals(2, sent.size)
    for (message in sent) {
      val id = SignalDatabase.messages.getMessageFor(message.sentTimeMillis, recipients.self)!!.id
      val saved = SignalDatabase.messages.getOutgoingMessage(id)
      val displayed = MentionUtil.updateBodyAndMentionsWithDisplayNames(context, saved.body, saved.mentions).body.toString()
      assertFalse(displayed.contains('\uFFFC'))
      assertTrue(displayed.startsWith("@Applicant "))
      assertTrue(displayed.contains("!approve @Applicant 1"))
      assertTrue(displayed.contains("!deny @Applicant 1"))
    }
  }

  @Test fun `shared answers keep mode one requests private and recheck room roles for notices and reminders`() {
    val admin = recipients.createRecipient("Source admin")
    val reviewer = recipients.createRecipient("Room admin")
    val applicant = recipients.createRecipient("Applicant")
    val member = recipients.createRecipient("Member")
    val first = recipients.createGroup(admin)
    val second = recipients.createGroup(admin)
    val room = recipients.createGroup(admin, reviewer, applicant, member)
    listOf(admin, applicant, member).forEach { demote(room, it) }
    val now = System.currentTimeMillis()
    val ordinary = waitingForResponse(first, room, applicant, now - 20000)
    val delegated = waitingForResponse(second, room, applicant, now - 20000)
    update(delegated.source, "mode", "2")
    update(delegated.source, "mentionadmins", "1")
    val answer = incoming(applicant, room.groupId, "I want to join", now - 1000)
    observe(answer)
    fun targets(message: OutgoingMessage): Set<RecipientId> {
      val native = SignalDatabase.messages.getMessageFor(message.sentTimeMillis, Recipient.self().id)!!
      return GatewayAudience.targets(context, GatewayAudience.metadata(context, native.id), message.threadRecipient)
    }
    val firstNotice = sent.single { it.body.contains("!approve \uFFFC 1") }
    val secondNotice = sent.single { it.body.contains("!approve \uFFFC 2") }
    assertNotEquals(store.request(ordinary.id)!!.data.getLong("notificationId"), store.request(delegated.id)!!.data.getLong("notificationId"))
    assertEquals(setOf(admin), targets(firstNotice))
    assertFalse(firstNotice.mentions.any { it.recipientId == reviewer })
    assertEquals(setOf(admin, reviewer), targets(secondNotice))
    assertTrue(secondNotice.mentions.any { it.recipientId == reviewer })
    assertFalse(secondNotice.body.contains("Signal Community"))
    assertFalse(secondNotice.mentions.any { it.recipientId == member })
    update(delegated.source, "mentionadmins", "0")
    SignalGatewayPlatform(context, store).send(store.request(delegated.id)!!, "admin-reminder", "administrator_reminder",
      mapOf("remaining_hours" to "60"), answer)
    val reminder = sent.last()
    assertEquals(setOf(admin, reviewer), targets(reminder))
    assertFalse(reminder.mentions.any { it.recipientId == reviewer })
    update(delegated.source, "mode", "1")
    assertEquals(setOf(admin), targets(secondNotice))
    assertEquals(setOf(admin), targets(reminder))
    update(delegated.source, "mode", "2")
    demote(room, reviewer)
    assertEquals(setOf(admin), targets(secondNotice))
    assertEquals(setOf(admin), targets(reminder))
  }

  @Test fun `source administrator can approve an unanswered request using a native mention`() {
    val admin = recipients.createRecipient("Source admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin, applicant)
    demote(room, admin) // Room administration is not the source authorization.
    val unrelated = recipients.createRecipient("Unrelated")
    val otherRequest = waitingForResponse(source, room, unrelated, System.currentTimeMillis() - 20000)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    val input = incoming(admin, room.groupId, "!approve \uFFFC 1", mentions = listOf(Mention(applicant, 9, 1)))

    assertTrue(CommandController.handle(context, input))

    val claimed = store.request(request.id)!!
    assertEquals(GatewayPhase.APPROVING, claimed.phase)
    assertTrue(request.id > request.number)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(otherRequest.id)!!.phase)
    assertEquals(Recipient.resolved(admin).requireAci().toString(), claimed.data.getString("actor"))
    assertFalse(claimed.data.has("replyId"))
    assertTrue(jobs.any { it is GatewayWorkJob })
    assertTrue(sent.isEmpty())
  }

  @Test fun `reply decisions select the quoted applicant and require a number for multiple requests`() {
    val admin = recipients.createRecipient("Source admin")
    val applicant = recipients.createRecipient("Unknown")
    val other = recipients.createRecipient("Unknown")
    val room = recipients.createGroup(admin, applicant, other)
    demote(room, admin)
    val now = System.currentTimeMillis()
    val first = waitingForResponse(recipients.createGroup(admin), room, applicant, now - 20000)
    val second = waitingForResponse(recipients.createGroup(admin), room, applicant, now - 20000)
    val third = waitingForResponse(recipients.createGroup(admin), room, other, now - 20000)
    val answer = quoteFor(incoming(applicant, room.groupId, "My answer", now - 1000))
    val otherAnswer = quoteFor(incoming(other, room.groupId, "My answer", now - 2000))
    CommandController.handle(context, incoming(admin, room.groupId, "!deny", now, quote = answer))
    assertTrue(sent.single().body.contains("displayed number"))
    CommandController.handle(context, incoming(other, room.groupId, "!approve 1", now + 1, quote = answer))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(first.id)!!.phase)
    CommandController.handle(context, incoming(admin, room.groupId, "!approve 2", now + 2, quote = answer))
    CommandController.handle(context, incoming(admin, room.groupId, "!deny", now + 3, quote = otherAnswer))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(first.id)!!.phase)
    assertEquals(GatewayPhase.APPROVING, store.request(second.id)!!.phase)
    assertEquals(GatewayPhase.DENYING, store.request(third.id)!!.phase)
  }

  @Test fun `only the source admin can change its mode and the room shows the linked mode`() {
    val admin = recipients.createRecipient("Source admin")
    val reviewer = recipients.createRecipient("Room admin")
    val source = recipients.createGroup(admin, reviewer)
    val room = recipients.createGroup(reviewer)
    demote(source, reviewer)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    configureSource(source)
    val id = source.groupId.toString()
    update(id, "admin", "1")
    update(id, "enabled", "1")
    acceptConfigurationWrites()
    val original = xml
    CommandController.handle(context, incoming(reviewer, source.groupId, "!gateway mode 2"))
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(reviewer, room.groupId, "!gateway mode 2", 101))
    assertEquals(original, xml)
    assertEquals(reviewer, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("in the source group"))
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway mode 2", 102))
    assertEquals(admin, sent.last().threadRecipient.id)
    assertTrue(sent.last().body.contains("1 (Only source admins can approve or deny) → 2"))
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    assertEquals(GatewayMode.INCLUDE_ROOM_ADMINS, config.groups.getValue(id).mode)
    assertEquals(GatewayMode.SOURCE_ADMINS, config.groups.getValue(room.groupId.toString()).mode)
    assertTrue(privateGatewayStatus(reviewer, room.groupId, 103).contains("Mode 2 (1 linked source)"))
    CommandController.handle(context, incoming(admin, source.groupId, "!gateway mode 1", 104))
    assertEquals(GatewayMode.SOURCE_ADMINS, GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(id).mode)
  }

  @Test fun `both room decisions are rechecked under the native group lock and released on revocation`() {
    val reviewer = recipients.createRecipient("Reviewer")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(reviewer, applicant)
    demote(room, applicant)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    update(request.source, "mode", "2")
    val native = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    val pending = DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1)
    SignalDatabase.groups.update(source.groupId, native.copy(requestingMembers = listOf(pending)), null)
    mockkStatic(GatewayGroupActions::class)
    var checks = 0
    every { GatewayGroupActions.apply(any(), source.groupId, any(), any(), any()) } answers {
      val guard = arg<Runnable>(4)
      guard.run()
      checks++
      if (arg<String>(3) == "DENY") update(request.source, "mode", "1") else demote(room, reviewer)
      guard.run()
      checks++
      null
    }
    listOf("!deny", "!approve").forEachIndexed { index, command ->
      update(request.source, "mode", "2")
      CommandController.handle(context, incoming(reviewer, room.groupId, "$command \uFFFC 1", 100L + index, mentions = listOf(Mention(applicant, command.length + 1, 1))))
      assertEquals(if (index == 0) GatewayPhase.DENYING else GatewayPhase.APPROVING, store.request(request.id)!!.phase)
      GatewayEngine(store, SignalGatewayPlatform(context, store)).step(request.id)
      assertEquals(index + 1, checks)
      assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
      assertFalse(store.request(request.id)!!.data.has("actor"))
      assertTrue(sent.last().body.contains("permission"))
    }
  }

  @Test fun `queued numbered command cannot target a later applicant session with the same number`() {
    val admin = recipients.createRecipient("Source admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin, applicant)
    val started = System.currentTimeMillis() - 20000
    val old = waitingForResponse(source, room, applicant, started)
    val input = incoming(admin, room.groupId, "!approve \uFFFC 1", started + 1000, receivedTime = started + 1000, mentions = listOf(Mention(applicant, 9, 1)))
    store.finish(store.request(old.id)!!, "manual")
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    val fresh = store.intake(config.groups.getValue(source.groupId.toString()), Recipient.resolved(applicant).requireAci().toString(), 2, config.defaults, started + 2000)
    assertEquals(1L, fresh.number)

    CommandController.handle(context, input)

    assertEquals(GatewayPhase.INTAKE, store.request(fresh.id)!!.phase)
    assertTrue(sent.single().body.contains("predates the current review"))
    val current = incoming(admin, room.groupId, "!approve \uFFFC 1", started + 3000, receivedTime = started + 3000, mentions = listOf(Mention(applicant, 9, 1)))
    CommandController.handle(context, current)
    assertEquals(GatewayPhase.APPROVING, store.request(fresh.id)!!.phase)
  }

  @Test fun `review timing commands require source administration confirm privately and restore defaults`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    demote(room, applicant)
    waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(applicant, room.groupId, "!gateway autodeny 24"))
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway adminreminder 6", 101))
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway autodeny 48", 102))
    var policy = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString())
    assertEquals(6L, policy.adminReminderHours)
    assertEquals(48L, policy.autoDenyHours)
    assertTrue(sent.all { it.threadRecipient.id == admin })
    assertTrue(sent.last().body.contains("Automatic denial period after screening"))
    val status = privateGatewayStatus(admin, room.groupId, 103)
    assertTrue(status.contains("after 6 hours"))
    assertTrue(status.contains("after 48 hours"))
    assertTrue(status.contains("!gateway adminreminder"))
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway autodeny 6", 104))
    assertTrue(sent.last().body.contains("Administrator reminder must precede automatic denial"))
    assertEquals(48L, GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).autoDenyHours)
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway adminreminder default", 105))
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway autodeny default", 106))
    policy = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString())
    assertNull(policy.adminReminderHours)
    assertNull(policy.autoDenyHours)
    val defaults = privateGatewayStatus(admin, room.groupId, 107)
    assertTrue(defaults.contains("after 12 hours"))
    assertTrue(defaults.contains("after 72 hours"))
  }

  @Test fun `elapsed review reminders quote the answer and target only that sources current admins`() {
    listOf(true, false).forEachIndexed { index, mentionAdmins ->
      val admin = recipients.createRecipient("Source admin $index")
      val absentAdmin = recipients.createRecipient("Absent source admin $index")
      val otherAdmin = recipients.createRecipient("Other source admin $index")
      val applicant = recipients.createRecipient("Applicant $index")
      val source = recipients.createGroup(admin, absentAdmin)
      val other = recipients.createGroup(otherAdmin)
      val room = recipients.createGroup(admin, otherAdmin, applicant)
      val now = System.currentTimeMillis()
      val request = waitingForResponse(source, room, applicant, now - 20000)
      waitingForResponse(other, room, applicant, now - 20000)
      update(source.groupId.toString(), "mentionadmins", if (mentionAdmins) "1" else "0")
      val aci = Recipient.resolved(applicant).requireAci()
      val state = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
      SignalDatabase.groups.update(source.groupId, state.copy(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString(), timestamp = 1))), null)
      val replyId = incoming(applicant, room.groupId, "I would like to join", now - 10000)
      store.satisfy(room.groupId.toString(), aci.toString(), replyId, now)
      val reviewing = store.request(request.id)!!
      store.save(reviewing, reviewing.transition { it.put("reviewAt", now - 13 * 3_600_000L).put("notified", true) })
      sent.clear()
      val engine = GatewayEngine(store, SignalGatewayPlatform(context, store))
      engine.step(request.id); engine.step(request.id)
      val reminder = sent.single()
      assertTrue(reminder.body.contains("still waiting for a decision"))
      assertTrue(reminder.body.contains("!approve ￼ 1"))
      assertFalse(reminder.body.contains("!approve ￼ 2"))
      assertFalse(reminder.body.contains("{remaining_hours}"))
      assertEquals(now - 10000, reminder.outgoingQuote!!.id)
      assertEquals(mentionAdmins, reminder.mentions.any { it.recipientId == admin })
      assertFalse(reminder.mentions.any { it.recipientId == otherAdmin || it.recipientId == absentAdmin || it.recipientId == recipients.self })
      val native = SignalDatabase.messages.getMessageFor(reminder.sentTimeMillis, Recipient.self().id)!!
      val metadata = GatewayAudience.metadata(context, native.id)
      assertEquals(request.id to "administrator_reminder", store.outgoingRequest(reminder.sentTimeMillis))
      assertEquals(setOf(admin), GatewayAudience.targets(context, metadata, reminder.threadRecipient))
      demote(source, admin)
      assertTrue(GatewayAudience.targets(context, metadata, reminder.threadRecipient).isEmpty())
      val claimed = store.request(request.id)!!
      store.save(claimed, claimed.transition(GatewayPhase.APPROVING))
      assertFalse(GatewayRuntime.maySend(context, reminder.sentTimeMillis, room.recipientId.toLong(), native.id))
    }
  }

  @Test fun `review reminder supports legacy XML and an empty admin audience stays restricted`() {
    val applicant = recipients.createRecipient("Applicant")
    val absentAdmin = recipients.createRecipient("Absent admin")
    val source = recipients.createGroup(absentAdmin)
    val room = recipients.createGroup(applicant)
    val now = System.currentTimeMillis()
    val request = waitingForResponse(source, room, applicant, now - 20000)
    val replyId = incoming(applicant, room.groupId, "An answer", now - 10000)
    store.satisfy(room.groupId.toString(), request.aci, replyId, now)
    val document = CommandDocument.parse(xml)
    val responses = document.document.documentElement.direct("gateway")!!.direct("responses")!!
    listOf("administrator_reminder", "review_timeout").forEach { name ->
      responses.directChildren("message").first { it.getAttribute("id") == name }.let(responses::removeChild)
    }
    xml = document.toXml()
    val platform = SignalGatewayPlatform(context, store)
    val reviewing = store.request(request.id)!!
    platform.send(reviewing, "admin-reminder", "administrator_reminder", mapOf("remaining_hours" to "60"), replyId)
    val reminder = sent.single()
    assertTrue(reminder.body.contains("within 60 hour(s)"))
    val native = SignalDatabase.messages.getMessageFor(reminder.sentTimeMillis, Recipient.self().id)!!
    val metadata = GatewayAudience.metadata(context, native.id)
    assertTrue(metadata.isNotEmpty())
    assertTrue(GatewayAudience.targets(context, metadata, reminder.threadRecipient).isEmpty())
    store.finish(reviewing, "review_expired")
    val finished = store.request(request.id)!!
    store.compactFinished(finished)
    store.prune(finished, true, true, true)
    assertNull(store.request(request.id))
    assertFalse(GatewayRuntime.maySend(context, reminder.sentTimeMillis, room.recipientId.toLong(), native.id))
    platform.send(finished, "outcome", "outcome", mapOf("confirmed_result" to "review_expired"))
    assertTrue(sent.last().body.contains("Denied because no administrator approved"))
    platform.send(finished, "manual-outcome", "outcome", mapOf("confirmed_result" to "review_expired; source request pending; manual action required"))
    assertTrue(sent.last().body.contains("join request remains pending"))
    assertFalse(sent.last().body.contains("Result: Denied"))
  }
}
