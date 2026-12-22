/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayIsolationDeleteJob
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobs.PushGroupSendJob
import org.thoughtcrime.securesms.messages.GroupSendUtil
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayIsolationTest : AssistantIntegrationTest() {
  @Test fun `isolation includes the applicant and current admins but keeps review details with reviewers`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(admin, applicant, peer)
    listOf(applicant, peer).forEach { demote(room, it) }
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "isolateusers", "1")
    val platform = SignalGatewayPlatform(context, store)
    val prompt = platform.send(request, "prompt", "spam", mapOf("spamtext" to "Why join?"))
    platform.send(request, "reminder", "spam_reminder", quoteId = prompt)
    platform.send(request, "short", "response_too_short")
    platform.send(request, "waiting", "waiting_for_review")
    platform.send(request, "outcome", "outcome", mapOf("confirmed_result" to "approved"))
    assertEquals(5, sent.size)
    sent.forEach {
      assertEquals(room.recipientId, it.threadRecipient.id)
      assertEquals(setOf(applicant, admin), GatewayAudience.targets(context, audienceOf(it), it.threadRecipient))
    }
    assertEquals(request.id to "spam", store.outgoingRequest(sent.first().sentTimeMillis))
    val answer = incoming(applicant, room.groupId, "I would like to join", 100)
    store.satisfy(request.room, request.aci, answer, System.currentTimeMillis())
    platform.notify(listOf(store.request(request.id)!!), answer)
    val notice = sent.last()
    assertTrue(notice.mentions.any { it.recipientId == applicant })
    assertEquals(setOf(admin), GatewayAudience.targets(context, audienceOf(notice), notice.threadRecipient))
  }

  @Test fun `isolated departure notices go to room and source admins still in the room and recheck roles`() {
    val roomAdmin = recipients.createRecipient("Room admin")
    val sourceAdmin = recipients.createRecipient("Source admin")
    val absentAdmin = recipients.createRecipient("Absent admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val source = recipients.createGroup(sourceAdmin, absentAdmin)
    val room = recipients.createGroup(roomAdmin, sourceAdmin, peer)
    listOf(sourceAdmin, peer).forEach { demote(room, it) }
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    update(request.room, "isolateusers", "1")
    store.finish(request, "spam_test_failed_departure")
    val platform = SignalGatewayPlatform(context, store)
    val engine = GatewayEngine(store, platform)
    engine.step(request.id)
    val outcome = sent.single()
    val id = store.request(request.id)!!.data.getLong("auditId")
    assertEquals(applicant, outcome.mentions.single().recipientId)
    GatewayAudience.prepareReceipts(context, id)
    assertEquals(setOf(roomAdmin, sourceAdmin), SignalDatabase.groupReceipts.getGroupReceiptInfo(id).map { it.recipientId }.toSet())
    val metadata = GatewayAudience.metadata(context, id)
    fun targets() = GatewayAudience.targets(context, metadata, outcome.threadRecipient)
    assertEquals(setOf(roomAdmin, sourceAdmin), targets())
    demote(source, sourceAdmin)
    assertEquals(setOf(roomAdmin), targets())
    demote(room, roomAdmin)
    assertTrue(targets().isEmpty())
    // Transport should retire the message without a broadcast or a permanent red retry indicator.
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val job = PushGroupSendJob(id, room.recipientId, emptySet(), false, false, metadata)
    job.setContext(context)
    job.onPushSend()
    assertFalse(SignalDatabase.messages.getMessageRecord(id).isFailed)
    assertTrue(SignalDatabase.groupReceipts.getGroupReceiptInfo(id).all { it.status == GroupReceiptTable.STATUS_SKIPPED })
    engine.step(request.id)
    assertNull(store.request(request.id))
    assertEquals(1, sent.size)
  }

  @Test fun `isolated prompt reaches the applicant and admins through the restored native send job`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(admin, applicant, peer)
    listOf(applicant, peer).forEach { demote(room, it) }
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(request.room, "isolateusers", "1")
    val platform = SignalGatewayPlatform(context, store)
    val id = platform.send(request, "prompt", "spam", mapOf("spamtext" to "Why join?"))!!
    val metadata = GatewayAudience.metadata(context, id)
    GatewayAudience.prepareReceipts(context, id, metadata)
    val queued = PushGroupSendJob(id, room.recipientId, emptySet(), false, false, metadata)
    val job = PushGroupSendJob.Factory().create(queued.parameters, queued.serialize()) as PushGroupSendJob
    job.setContext(context)
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    mockkStatic(GroupSendUtil::class, ProfileKeyUtil::class) {
      every { ProfileKeyUtil.getSelfProfileKey() } returns ProfileKey(ByteArray(32) { 1 })
      val targets = mutableListOf<RecipientId>()
      every { GroupSendUtil.sendResendableDataMessage(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
        targets += arg<List<Recipient>>(3).map { it.id }
        val data = arg<org.whispersystems.signalservice.api.messages.SignalServiceDataMessage>(7)
        assertTrue(data.body.get().contains("Why join?"))
        assertEquals(Recipient.resolved(applicant).requireAci(), data.mentions.get().single().serviceId)
        emptyList()
      }
      job.onPushSend()
      assertEquals(setOf(applicant, admin), targets.toSet())
      assertEquals(2, targets.size)
      assertNotNull(platform.sendState(id).sentAt)
    }
  }

  @Test fun `a skipped applicant cannot start a screening timer from an admin copy`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    demote(room, applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(request.room, "isolateusers", "1")
    val platform = SignalGatewayPlatform(context, store)
    val id = platform.send(request, "prompt", "spam", mapOf("spamtext" to "Why join?"))!!
    GatewayAudience.prepareReceipts(context, id)
    SignalDatabase.groupReceipts.setSkipped(setOf(applicant), id)
    SignalDatabase.groupReceipts.update(admin, id, GroupReceiptTable.STATUS_READ, System.currentTimeMillis())
    SignalDatabase.messages.markAsSent(id)
    assertEquals(GatewaySendState(failed = true), platform.sendState(id))
  }

  @Test fun `isolation covers every page deduplicates mentions and never widens the original audience`() {
    val first = recipients.createRecipient("First")
    val second = recipients.createRecipient("Second")
    val peer = recipients.createRecipient("Peer")
    val outsider = recipients.createRecipient("Outsider")
    val admin = recipients.createRecipient("Admin")
    val room = recipients.createGroup(first, second, peer, admin)
    listOf(first, peer).forEach { demote(room, it) }
    configureSource(room)
    val id = room.groupId.toString()
    val platform = SignalGatewayPlatform(context, store)
    val chat = Recipient.resolved(room.recipientId)
    val reply = joinReplies(listOf(first, first, second, outsider).map {
      val mention = platform.mention(Recipient.resolved(it).requireAci().toString())
      CommandReply(mention.text, emptyList(), emptyList(), mention.mentions)
    })
    platform.sendOnce("ordinary", 0, "test", chat, reply)
    assertTrue(audienceOf(sent.single()).isEmpty())
    update(id, "isolateusers", "1")
    platform.sendOnce("plain", 0, "test", chat, CommandReply("No mentions", emptyList(), emptyList()))
    assertTrue(audienceOf(sent.last()).isEmpty())
    sent.clear()
    platform.sendOnce("isolated", 0, "test", chat, reply.copy(text = reply.text + "\n" + "long reply ".repeat(1200)))
    assertTrue(sent.size > 1)
    assertTrue(sent.last().mentions.isEmpty())
    val caps = sent.map(::audienceOf)
    caps.forEach { assertEquals(setOf(first, second, admin), GatewayAudience.targets(context, it, chat)) }
    update(id, "isolateusers", "0")
    demote(room, admin)
    demote(room, second)
    caps.forEach { assertEquals(setOf(first, second), GatewayAudience.targets(context, it, chat)) }
    val current = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(first).requireAci().toByteString()
    SignalDatabase.groups.update(room.groupId, current.copy(members = current.members.filter { it.aciBytes != aci }), null)
    caps.forEach { assertEquals(setOf(second), GatewayAudience.targets(context, it, chat)) }
  }

  @Test fun `isolated mentions with no eligible viewers create no failed message or group broadcast`() {
    val outsider = recipients.createRecipient("Outsider")
    val member = recipients.createRecipient("Member")
    val room = recipients.createGroup(member)
    demote(room, member)
    configureSource(room)
    update(room.groupId.toString(), "isolateusers", "1")
    val platform = SignalGatewayPlatform(context, store)
    val mention = platform.mention(Recipient.resolved(outsider).requireAci().toString())
    val ids = platform.sendOnce("departed", 0, "status", Recipient.resolved(room.recipientId), CommandReply(mention.text, emptyList(), emptyList(), mention.mentions))
    assertTrue(ids.isEmpty())
    assertTrue(sent.isEmpty())
    assertTrue(store.pendingOutgoing().isEmpty())
    verify(exactly = 0) { MessageSender.send(any(), any(), any(), any(), any(), any()) }

    val request = waitingForResponse(room, room, outsider, System.currentTimeMillis() - 20000)
    store.finish(request, "spam_test_failed_departure")
    val engine = GatewayEngine(store, platform)
    engine.step(request.id)
    assertNull(store.request(request.id))
    assertTrue(sent.isEmpty())
    assertTrue(store.pendingOutgoing().isEmpty())
  }

  @Test fun `retrying an older failed isolated notice cannot add admins or fall back to group members`() {
    val admin = recipients.createRecipient("Admin")
    val room = recipients.createGroup(admin)
    configureSource(room)
    val id = recipients.insertOutgoingMessage(room.recipientId, "Already left", System.currentTimeMillis())
    val message = SignalDatabase.messages.getMessageRecord(id)
    val legacy = """audience:{"acis":[],"scopes":["mentioned"],"root":0,"reviews":[]}"""
    store.setAudience(message.dateSent, legacy)
    GatewayAudience.prepareReceipts(context, id)
    SignalDatabase.messages.markAsSentFailed(id)
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val job = PushGroupSendJob(id, room.recipientId, emptySet(), false, false, GatewayAudience.metadata(context, id))
    job.setContext(context)
    job.onAdded()
    job.onPushSend()
    val result = SignalDatabase.messages.getMessageRecord(id)
    assertFalse(result.isPending || result.isFailed)
    assertTrue(SignalDatabase.groupReceipts.getGroupReceiptInfo(id).isEmpty())
    assertTrue(GatewayAudience.targets(context, legacy, result.toRecipient).isEmpty())
  }

  @Test fun `isolation control requires room administration and preserves source administrators`() {
    val sourceAdmin = recipients.createRecipient("Source admin")
    val roomAdmin = recipients.createRecipient("Room admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val source = recipients.createGroup(sourceAdmin)
    val room = recipients.createGroup(roomAdmin, sourceAdmin, applicant, peer)
    listOf(sourceAdmin, applicant, peer).forEach { demote(room, it) }
    waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    acceptConfigurationWrites()
    CommandController.handle(context, incoming(sourceAdmin, room.groupId, "!gateway isolateusers enable"))
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(roomAdmin, room.groupId, "!gateway isolateusers enable", 101))
    assertEquals(roomAdmin, sent.single().threadRecipient.id)
    val message = incoming(applicant, room.groupId, "!hello", System.currentTimeMillis())
    observe(message)
    assertEquals(setOf(peer), GatewayIsolation.targets(context, message, fresh = true))
    assertEquals(1, jobs.filterIsInstance<GatewayIsolationDeleteJob>().size)
    assertEquals("!hello", SignalDatabase.messages.getMessageRecord(message).body)
    CommandController.handle(context, incoming(roomAdmin, room.groupId, "!gateway isolateusers disable", 102))
    assertTrue(GatewayIsolation.targets(context, message, fresh = true).isEmpty())
  }

  @Test fun `isolation serializes a shrinking audience and retains the original and linked-device copies`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val formerAdmin = recipients.createRecipient("Former admin")
    val room = recipients.createGroup(admin, applicant, peer, formerAdmin)
    listOf(applicant, peer).forEach { demote(room, it) }
    waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "isolateusers", "1")
    val messageId = incoming(applicant, room.groupId, "!hello", System.currentTimeMillis())
    val job = GatewayIsolationDeleteJob.create(context, messageId)!!
    val restored = GatewayIsolationDeleteJob.Factory().create(job.parameters, job.serialize())
    demote(room, formerAdmin) // A later non-admin must not be added to the queued cap.
    mockkStatic(org.thoughtcrime.securesms.messages.GroupSendUtil::class)
    mockkStatic(org.thoughtcrime.securesms.jobs.GroupSendJobHelper::class)
    try {
      every { org.thoughtcrime.securesms.messages.GroupSendUtil.sendUnresendableDataMessage(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
        assertEquals(listOf(peer), arg<List<Recipient>>(2).map { it.id })
        val deletion = arg<org.whispersystems.signalservice.api.messages.SignalServiceDataMessage>(5)
        assertTrue(deletion.isRecipientScopedAdminDelete)
        assertEquals(SignalDatabase.messages.getMessageRecord(messageId).dateSent, deletion.adminDelete.get().targetSentTimestamp)
        assertEquals(Recipient.resolved(applicant).requireAci(), deletion.adminDelete.get().targetAuthor)
        emptyList()
      }
      every { org.thoughtcrime.securesms.jobs.GroupSendJobHelper.getCompletedSends(any(), any()) } answers {
        org.thoughtcrime.securesms.jobs.GroupSendJobHelper.SendResult(firstArg<List<Recipient>>(), emptyList(), emptyList(), emptyList())
      }
      restored.setContext(context)
      assertTrue(restored.run().isSuccess)
      assertEquals("!hello", SignalDatabase.messages.getMessageRecord(messageId).body)
      assertFalse(SignalDatabase.messages.getMessageRecord(messageId).isRemoteDelete)
      assertTrue(org.json.JSONArray(JsonJobData.deserialize(restored.serialize()).getString("recipients")).length() == 0)
      val noTargets = GatewayIsolationDeleteJob.Factory().create(restored.parameters, restored.serialize())
      noTargets.setContext(context)
      assertTrue(noTargets.run().isSuccess)
      verify(exactly = 1) { org.thoughtcrime.securesms.messages.GroupSendUtil.sendUnresendableDataMessage(any(), any(), any(), any(), any(), any(), any(), any()) }
    } finally {
      unmockkStatic(org.thoughtcrime.securesms.messages.GroupSendUtil::class)
      unmockkStatic(org.thoughtcrime.securesms.jobs.GroupSendJobHelper::class)
    }
  }

  @Test fun `isolation protects newly promoted administrators and respects pause`() {
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(applicant, peer)
    listOf(applicant, peer).forEach { demote(room, it) }
    waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "isolateusers", "1")
    val message = incoming(applicant, room.groupId, "!hello", System.currentTimeMillis())
    assertEquals(setOf(peer), GatewayIsolation.targets(context, message, fresh = true))
    val state = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(peer).requireAci().toByteString()
    SignalDatabase.groups.update(room.groupId, state.copy(members = state.members.map { if (it.aciBytes == aci) it.copy(role = Member.Role.ADMINISTRATOR) else it }), null)
    assertTrue(GatewayIsolation.targets(context, message, fresh = true).isEmpty())
    demote(room, peer)
    val document = CommandDocument.parse(xml)
    GatewayConfiguration.setPaused(document, true)
    xml = document.toXml()
    assertTrue(GatewayIsolation.targets(context, message, fresh = true).isEmpty())
  }
}
