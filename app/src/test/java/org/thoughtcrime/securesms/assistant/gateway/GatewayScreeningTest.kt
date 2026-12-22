/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.configuration.directChildren
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.GroupTestingUtils.TestGroupInfo

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayScreeningTest : AssistantIntegrationTest() {
  @Test fun `the thank you and admin notice quote the answer even when the applicant quoted another message`() {
    listOf(true, false).forEachIndexed { index, quotingPrompt ->
      val applicant = recipients.createRecipient("Applicant $index")
      val other = recipients.createRecipient("Other $index")
      val room = recipients.createGroup(applicant, other)
      val promptAt = System.currentTimeMillis() - 20000
      val request = waitingForResponse(room, room, applicant, promptAt)
      val targetId = if (quotingPrompt) {
        recipients.insertOutgoingMessage(room.recipientId, "Why would you like to join?", promptAt)
      } else {
        incoming(other, room.groupId, "Another conversation", promptAt - 1000)
      }
      val target = SignalDatabase.messages.getMessageRecord(targetId)
      val quote = QuoteModel(target.dateSent, target.fromRecipient.id, target.body, QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
      val answerId = incoming(applicant, room.groupId, "I'd like to participate", promptAt + 1000, quote = quote)
      assertNotNull((SignalDatabase.messages.getMessageRecord(answerId) as MmsMessageRecord).quote)
      val before = sent.size

      observe(answerId)

      assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
      assertEquals(answerId, store.request(request.id)!!.data.getLong("replyId"))
      assertEquals(before + 2, sent.size)
      assertTrue(sent[before].body.contains("Please wait"))
      sent.drop(before).forEach { reply ->
        val answer = requireNotNull(reply.outgoingQuote)
        assertEquals("I'd like to participate", answer.text)
        assertEquals(applicant, answer.author)
        assertEquals(promptAt + 1000, answer.id)
      }
    }
  }

  @Test fun `text quoting a media message counts without deleting the applicant reply`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val promptAt = System.currentTimeMillis() - 20000
    val request = waitingForResponse(room, room, applicant, promptAt)
    update(room.groupId.toString(), "deletemedia", "1")
    val quote = QuoteModel(promptAt - 1000, recipients.self, "A photo", QuoteMissingState.None, image(quoted = true), null, QuoteModel.Type.NORMAL, null)
    val answerId = incoming(applicant, room.groupId, "I enjoy this topic", promptAt + 1000, quote = quote)
    val message = SignalDatabase.messages.getMessageRecord(answerId).withAttachments() as MmsMessageRecord
    assertTrue(message.quote!!.attachment.slides.isNotEmpty())
    assertTrue(message.slideDeck.slides.isEmpty())

    observe(answerId)

    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
    assertTrue(jobs.filterIsInstance<AdminDeleteSendJob>().isEmpty())
    assertEquals(promptAt + 1000, sent.last().outgoingQuote!!.id)
  }

  @Test fun `quoted content alone and quoted commands do not satisfy screening`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val promptAt = System.currentTimeMillis() - 20000
    val request = waitingForResponse(room, room, applicant, promptAt)
    val quote = QuoteModel(promptAt, recipients.self, "Nonempty quoted question", QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
    listOf("", "   ", "!help", "#command").forEachIndexed { index, body ->
      observe(incoming(applicant, room.groupId, body, promptAt + 1000 + index, quote = quote))
      assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    }
    assertTrue(sent.isEmpty())
  }

  @Test fun `media attached to a quoted reply does not satisfy screening even with a caption`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val promptAt = System.currentTimeMillis() - 20000
    val request = waitingForResponse(room, room, applicant, promptAt)
    val quote = QuoteModel(promptAt, recipients.self, "The question", QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
    val answerId = incoming(applicant, room.groupId, "A caption", promptAt + 1000, quote = quote, attachments = listOf(image()))
    assertTrue((SignalDatabase.messages.getMessageRecord(answerId).withAttachments() as MmsMessageRecord).slideDeck.slides.isNotEmpty())

    observe(answerId)

    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    assertTrue(sent.isEmpty())
  }

  @Test fun `quoted replies still require the applicant identity and must follow the prompt`() {
    val applicant = recipients.createRecipient("Applicant")
    val other = recipients.createRecipient("Other")
    val room = recipients.createGroup(applicant, other)
    val promptAt = System.currentTimeMillis() - 20000
    val request = waitingForResponse(room, room, applicant, promptAt)
    val quote = QuoteModel(promptAt - 2000, other, "Older message", QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
    observe(incoming(other, room.groupId, "I'll answer for them", promptAt + 1000, quote = quote))
    observe(incoming(applicant, room.groupId, "An earlier reply", promptAt - 1000, quote = quote, receivedTime = promptAt - 1000))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    assertTrue(sent.isEmpty())
  }

  @Test fun `one quoted answer satisfies the shared current batch while later prompts need another reply`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val promptAt = System.currentTimeMillis() - 20000
    val first = waitingForResponse(recipients.createGroup(), room, applicant, promptAt)
    val second = waitingForResponse(recipients.createGroup(), room, applicant, promptAt)
    val quote = QuoteModel(promptAt, recipients.self, "First question", QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
    val answerId = incoming(applicant, room.groupId, "My answer", promptAt + 1000, quote = quote, receivedTime = promptAt + 1000)
    observe(answerId)
    listOf(first, second).forEach {
      assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(it.id)!!.phase)
      assertEquals(answerId, store.request(it.id)!!.data.getLong("replyId"))
    }
    assertEquals(3, sent.size)
    sent.forEach { assertEquals(promptAt + 1000, it.outgoingQuote!!.id) }
    val third = waitingForResponse(recipients.createGroup(), room, applicant, promptAt + 2000)
    observe(answerId) // Replayed older work cannot satisfy the new prompt.
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(third.id)!!.phase)
    assertEquals(3, sent.size)

    val laterAnswer = incoming(applicant, room.groupId, "Another answer", promptAt + 3000, quote = quote, receivedTime = promptAt + 3000)
    observe(laterAnswer)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(third.id)!!.phase)
    assertEquals(laterAnswer, store.request(third.id)!!.data.getLong("replyId"))
    assertEquals(5, sent.size)
    sent.takeLast(2).forEach { assertEquals(promptAt + 3000, it.outgoingQuote!!.id) }
    listOf(first, second).forEach { assertEquals(answerId, store.request(it.id)!!.data.getLong("replyId")) }
  }

  @Test fun `minimum response command is private and short replies retain the original deadline`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    demote(room, applicant)
    val promptAt = System.currentTimeMillis() - 20000
    val request = waitingForResponse(room, room, applicant, promptAt)
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway minresponsechars 20"))
    assertEquals(admin, sent.last().threadRecipient.id)
    assertEquals(20, GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).minResponseChars)
    val short = incoming(applicant, room.groupId, "Yes", promptAt + 1000)
    observe(short); observe(short)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    assertEquals(promptAt, store.request(request.id)!!.data.getLong("promptAt"))
    assertEquals(2, sent.size)
    assertTrue(sent.last().body.contains("at least 20"))
    assertTrue(sent.last().body.contains("Please tell us briefly"))
    observe(incoming(applicant, room.groupId, "I would like to discuss Signal features", promptAt + 2000))
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
    assertTrue(sent[sent.lastIndex - 1].body.contains("Please wait"))
    assertEquals(promptAt + 2000, sent[sent.lastIndex - 1].outgoingQuote!!.id)
    val notice = SignalDatabase.messages.getMessageFor(sent.last().sentTimeMillis, Recipient.self().id)!!
    assertEquals(setOf(admin), GatewayAudience.targets(context, GatewayAudience.metadata(context, notice.id), sent.last().threadRecipient))
    CommandController.handle(context, incoming(admin, room.groupId, "!gateway minresponsechars default", promptAt + 3000))
    assertNull(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).minResponseChars)
  }

  @Test fun `question commands repeat the original privately without changing the screening or extending its deadline`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(admin, applicant, peer)
    demote(room, peer)
    val request = questionReview(room, applicant)
    val original = sent.single()
    update(request.source, "spamtext", "Replacement question for future applicants")
    val invocation = incoming(applicant, room.groupId, "!question")
    observe(invocation)
    repeat(2) { assertTrue(CommandController.handle(context, invocation)) }
    val prefix = "!gateway resend "
    fun resend(sender: RecipientId, time: Long) = incoming(sender, room.groupId, prefix + "\uFFFC", time, mentions = listOf(Mention(applicant, prefix.length, 1)))
    assertTrue(CommandController.handle(context, resend(admin, 101)))
    assertEquals(3, sent.size)
    assertEquals(3, sent.map { it.sentTimeMillis }.distinct().size)
    sent.drop(1).forEach {
      assertEquals(original.body, it.body)
      assertEquals(applicant, it.mentions.single().recipientId)
      assertEquals(setOf(applicant, admin), GatewayAudience.targets(context, audienceOf(it), it.threadRecipient))
      assertEquals(request.id to "spam_resend", store.outgoingRequest(it.sentTimeMillis))
    }
    assertEquals(request.version, store.request(request.id)!!.version)
    assertTrue(CommandController.handle(context, incoming(peer, room.groupId, "!question", 102)))
    assertTrue(CommandController.handle(context, resend(peer, 103)))
    assertTrue(CommandController.handle(context, incoming(applicant, body = "!question", timestamp = 104)))
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 105, receivedTime = request.data.getLong("promptAt") - 1)))
    demote(room, admin)
    assertTrue(CommandController.handle(context, resend(admin, 106)))
    update(request.source, "throttle", "1")
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 107)))
    update(request.source, "throttle", "0")
    store.finish(request, "externally_approved")
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 108)))
    assertEquals(3, sent.size)
    assertFalse(GatewayRuntime.maySend(context, sent.last().sentTimeMillis))
  }

  @Test fun `question requests in a shared lobby respect the source role current generation and command switches`() {
    val admin = recipients.createRecipient("First source admin")
    val roomAdmin = recipients.createRecipient("Room admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, roomAdmin, applicant)
    demote(room, admin)
    demote(room, applicant)
    val first = recipients.createGroup(admin)
    val second = recipients.createGroup(roomAdmin)
    val now = System.currentTimeMillis()
    fun pending(group: TestGroupInfo, generation: Long) {
      val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
      val member = DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = generation)
      SignalDatabase.groups.update(group.groupId, state.copy(requestingMembers = listOf(member)), null)
    }
    val one = waitingForResponse(first, room, applicant, now - 20_000)
    val two = waitingForResponse(second, room, applicant, now - 20_000)
    pending(first, 1)
    pending(second, 1)
    val prefix = "!gateway resend "
    fun resend(sender: RecipientId, time: Long) {
      val id = incoming(sender, room.groupId, prefix + "\uFFFC", time, mentions = listOf(Mention(applicant, prefix.length, 1)))
      assertTrue(CommandController.handle(context, id))
    }
    resend(admin, 100)
    assertEquals(one.id, store.outgoingRequest(sent.single().sentTimeMillis)?.first)
    sent.clear()
    resend(roomAdmin, 101)
    assertEquals(listOf(one.id, two.id), sent.map { store.outgoingRequest(it.sentTimeMillis)?.first })
    sent.clear()
    assertTrue(CommandController.handle(context, incoming(applicant, first.groupId, "!question", 102)))
    assertTrue(sent.isEmpty())
    pending(first, 2)
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 103)))
    assertEquals(two.id, store.outgoingRequest(sent.single().sentTimeMillis)?.first)
    assertEquals("", audienceOf(sent.single()))
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!question", false)
    document.setCommandsActive("!gateway", false)
    xml = document.toXml()
    sent.clear()
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 104)))
    resend(roomAdmin, 105)
    assertTrue(sent.isEmpty())
  }

  @Test fun `manual question repeats keep every page private even after a continuation was read`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(admin, applicant, peer)
    demote(room, peer)
    questionReview(room, applicant, "A long question. ".repeat(600))
    val prompt = sent.toList()
    assertTrue(prompt.size > 1)
    read(applicant, prompt.last().sentTimeMillis)
    sent.clear()
    val invocation = incoming(applicant, room.groupId, "!question", 205)
    repeat(2) { assertTrue(CommandController.handle(context, invocation)) }
    assertEquals(prompt.map { it.body }, sent.map { it.body })
    sent.forEach {
      assertEquals(setOf(applicant, admin), GatewayAudience.targets(context, audienceOf(it), it.threadRecipient))
    }
  }

  @Test fun `reading the waiting for review reply leaves the unread question alone until a manual request`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    val request = questionReview(room, applicant)
    val original = sent.single()
    observe(incoming(applicant, room.groupId, "Here is my answer", 301))
    val review = store.request(request.id)!!
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, review.phase)
    val waiting = sent.single { store.outgoingRequest(it.sentTimeMillis)?.second == "waiting_for_review" }
    val waitingId = store.outgoingMessage(waiting.sentTimeMillis)
    GatewayAudience.prepareReceipts(context, waitingId)
    SignalDatabase.messages.markAsSent(waitingId)
    GatewayRuntime.sent(context, room.recipientId.toLong(), waiting.sentTimeMillis, waitingId)
    GatewayRuntime.work(context, request.id, "", emptyList(), 0)
    sent.clear()
    jobs.clear()

    read(applicant, waiting.sentTimeMillis)
    fun status(id: Long) = SignalDatabase.groupReceipts.getGroupReceiptInfo(id).single { it.recipientId == applicant }.status
    assertEquals(GroupReceiptTable.STATUS_READ, status(waitingId))
    assertEquals(GroupReceiptTable.STATUS_DELIVERED, status(request.data.getLong("promptId")))
    assertTrue(jobs.none { it is GatewayWorkJob })
    GatewayRuntime.work(context, request.id, "", emptyList(), 0)
    assertTrue(sent.isEmpty())

    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 302)))
    val repeated = sent.single()
    assertEquals(original.body, repeated.body)
    assertTrue(repeated.sentTimeMillis > waiting.sentTimeMillis)
    assertEquals(request.id to "spam_resend", store.outgoingRequest(repeated.sentTimeMillis))
    assertEquals(setOf(applicant, admin), GatewayAudience.targets(context, audienceOf(repeated), repeated.threadRecipient))
    assertEquals(review.version, store.request(request.id)!!.version)
    read(applicant, original.sentTimeMillis)
    assertTrue(GatewayRuntime.maySend(context, repeated.sentTimeMillis))
  }

  @Test fun `stored reads of a short answer reply or reminder never trigger a question resend during recovery`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = questionReview(room, applicant)
    val platform = SignalGatewayPlatform(context, store)
    for (kind in listOf("response_too_short", "spam_reminder")) {
      val followUp = platform.send(request, kind, kind, mapOf("spamtext" to "Why would you like to join?"))!!
      GatewayAudience.prepareReceipts(context, followUp)
      SignalDatabase.messages.markAsSent(followUp)
      SignalDatabase.groupReceipts.update(applicant, followUp, GroupReceiptTable.STATUS_READ, System.currentTimeMillis())
      sent.clear()
      GatewayRuntime.work(context, request.id, "", emptyList(), 0)
      assertTrue(sent.isEmpty())
    }
    assertEquals(request.version, store.request(request.id)!!.version)
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 500)))
    val repeat = sent.single()
    assertTrue(GatewayRuntime.maySend(context, repeat.sentTimeMillis))
    assertTrue(store.save(request, request.transition { it.put("removalMillis", 1) }))
    assertFalse(GatewayRuntime.maySend(context, repeat.sentTimeMillis))
    assertTrue(CommandController.handle(context, incoming(applicant, room.groupId, "!question", 501)))
    assertEquals(1, sent.size)
  }

  @Test fun `automatic question repeats queued by earlier versions are cancelled even for an open review`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = questionReview(room, applicant)
    val timestamp = sent.single().sentTimeMillis + 1
    val messageId = recipients.insertOutgoingMessage(room.recipientId, "Queued repeat", timestamp)
    val key = "review:${request.id}:question-auto:0"
    store.reserveOutgoing(key, request.id, "spam_auto_resend", timestamp)
    store.outgoingInserted(key, messageId)
    assertFalse(GatewayRuntime.maySend(context, timestamp, room.recipientId.toLong(), messageId))
    assertNull(store.outgoing(key))
    assertEquals(request.version, store.request(request.id)!!.version)
  }

  @Test fun `reminders repeat the question once even with legacy XML and no admin mentions`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    val platform = SignalGatewayPlatform(context, store)
    val question = "What brings you here?"
    for (legacy in listOf(false, true)) {
      if (legacy) {
        val document = CommandDocument.parse(xml)
        val responses = document.document.documentElement.direct("gateway")!!.direct("responses")!!
        responses.directChildren("message").single { it.getAttribute("id") == "spam_reminder" }
          .direct("text")!!.textContent = "{applicant}: please answer the question."
        xml = document.toXml()
      }
      platform.send(request, "reminder-$legacy", "spam_reminder", mapOf("spamtext" to question), request.data.getLong("promptId"))
      if (legacy) assertTrue(sent.last().body.contains("please answer the question."))
      assertEquals(1, sent.last().body.lines().count { it == question })
      assertEquals(applicant, sent.last().mentions.single().recipientId)
    }
  }

  private fun questionReview(room: TestGroupInfo, applicant: RecipientId, question: String = "Why would you like to join?"): GatewayRequest {
    every { recipients.signalStore.settings.isReadReceiptsEnabled } returns true
    demote(room, applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(request.room, "isolateusers", "1")
    val id = SignalGatewayPlatform(context, store).send(request, "prompt", "spam", mapOf("spamtext" to question))!!
    store.outgoingEvent(id).forEach { (_, page, _) ->
      GatewayAudience.prepareReceipts(context, page)
      SignalDatabase.messages.markAsSent(page)
      SignalDatabase.groupReceipts.update(applicant, page, GroupReceiptTable.STATUS_DELIVERED, System.currentTimeMillis())
    }
    assertTrue(store.save(request, request.transition { it.put("provisional", true).put("promptId", id) }))
    return store.request(request.id)!!
  }
}
