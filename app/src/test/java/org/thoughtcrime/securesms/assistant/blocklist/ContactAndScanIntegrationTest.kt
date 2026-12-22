/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import io.mockk.every
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.remoteconfig.RemoteConfig
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayDmScanRefreshJob
import org.thoughtcrime.securesms.assistant.jobs.GitHubAutoReplyJob
import org.thoughtcrime.securesms.contactshare.Contact
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.messages.DataMessageProcessor
import org.thoughtcrime.securesms.messages.OneTimeBatchCache
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.util.toDataMessage
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.BodyRange
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class ContactAndScanIntegrationTest : AssistantIntegrationTest() {
  @Test fun `contact card DM from a pending request survives job restoration with either contact sharing setting`() {
    every { GitHubAutoReply.isConfigured() } returns true
    every { recipients.signalStore.misc.keepViewOnceMessages } returns false
    every { AppDependencies.jobManager.addAll(any<List<Job>>()) } answers { jobs += firstArg<List<Job>>() }
    for (v2 in listOf(false, true)) {
      every { RemoteConfig.contactSharingV2 } returns v2
      val sender = Recipient.resolved(recipients.createRecipient("Stranger", profileSharing = false))
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(sender)
      val target = ACI.from(UUID.randomUUID())
      onlineBlocklist = setOf(target.toString())
      val card = DataMessage.Contact(name = DataMessage.Contact.Name(givenName = "Shared name"), aciBinary = target.toByteString())
      val message = DataMessage(timestamp = 100L, contact = listOf(card), body = if (v2) "!scan" else null)
      val envelope = Envelope(clientTimestamp = 100L, serverTimestamp = 101L, serverGuid = UUID.randomUUID().toString())
      val metadata = EnvelopeMetadata(sender.requireServiceId(), null, 1, false, null, recipients.selfAci, CiphertextMessage.WHISPER_TYPE)
      jobs.clear()
      sent.clear()
      DataMessageProcessor.process(context, sender, sender, envelope, Content(dataMessage = message), metadata, 102L, null, null, OneTimeBatchCache())

      assertFalse(RecipientUtil.isMessageRequestAccepted(threadId, sender))
      val job = jobs.filterIsInstance<GatewayCommandJob>().single()
      val data = JsonJobData.deserialize(job.serialize())
      assertEquals(!v2, data.hasString("contact_aci"))
      val stored = SignalDatabase.messages.getMessageRecord(data.getLong("message")) as MmsMessageRecord
      assertEquals(if (v2) target.toString() else null, stored.sharedContacts.single().aci)
      repeat(2) {
        val restored = GatewayCommandJob.Factory().create(job.parameters, job.serialize())
        restored.setContext(context)
        assertTrue(restored.run().isSuccess)
      }

      val reply = sent.single()
      assertEquals("This contact is on the ACI-Blocklist.", reply.body)
      assertEquals(sender.id, reply.threadRecipient.id)
      val replyId = SignalDatabase.messages.getMessageFor(reply.sentTimeMillis, recipients.self)!!.id
      val quote = SignalDatabase.messages.getOutgoingMessage(replyId).outgoingQuote!!
      assertEquals(stored.dateSent, quote.id)
      assertTrue(quote.text.contains("Shared name"))
      assertTrue(GatewayRuntime.preservesContact(context, sender.id.toLong(), reply.sentTimeMillis))
      SignalDatabase.messages.markAsSent(replyId)
      GatewayRuntime.sent(context, sender.id.toLong(), reply.sentTimeMillis, replyId)
      assertFalse(sender.fresh().isProfileSharing)
      assertFalse(GitHubAutoReplyJob.canReply(sender.fresh(), threadId))
      assertFalse(SignalDatabase.recipients.getByAci(target).isPresent)
      assertTrue(jobs.none { it is GitHubAutoReplyJob || it is GatewayDmScanRefreshJob })
    }
  }

  @Test fun `contact check uses only the card ACI and distinguishes no match from unavailable with legacy XML`() {
    xml = "<commands/>"
    val sender = recipients.createRecipient("Contact")
    val target = ACI.from(UUID.randomUUID())
    onlineBlocklist = setOf(Recipient.resolved(sender).requireAci().toString())
    assertTrue(CommandController.handle(context, contactInput(sender, target, 100)))
    assertEquals("This contact is not on the ACI-Blocklist.", sent.single().body)
    assertTrue(Recipient.resolved(sender).fresh().isProfileSharing)

    cachedBlocklist = null
    every { BlocklistCache.shared.get(false) } returns emptySet()
    assertTrue(CommandController.handle(context, contactInput(sender, target, 101)))
    assertTrue(sent.last().body.contains("unavailable"))
    cachedBlocklist = setOf(target.toString())
    assertTrue(CommandController.handle(context, contactInput(sender, target, 102)))
    assertEquals("This contact is on the ACI-Blocklist.", sent.last().body)
    assertEquals(3, sent.size)
    verify(exactly = 0) { BlocklistCache.shared.get(true) }
  }

  @Test fun `contact check never guesses from names or phone numbers or accepts multiple targets`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    onlineBlocklist = setOf(recipients.selfAci.toString())
    val card = Contact(null, recipients.selfAci.toString(), listOf(Contact.Phone(recipients.selfE164, Contact.Phone.Type.MOBILE, null)), emptyList(), emptyList(), null)
    CommandController.handle(context, incoming(sender, body = "", contacts = listOf(card)))
    CommandController.handle(context, contactInput(sender, ACI.UNKNOWN, 101))
    assertEquals(2, sent.size)
    assertTrue(sent.all { it.body.contains("valid Signal account ID") })
    CommandController.handle(context, incoming(sender, body = "", timestamp = 102, contacts = listOf(card, card)))
    assertEquals("Please share one contact at a time.", sent.last().body)
    verify(exactly = 0) { BlocklistCache.shared.get(any()) }
  }

  @Test fun `contact check cooldown silences repeat cards per caller independently of DM scans and releases failed sends`() {
    xml = xml.replace("<contactminutes>0", "<contactminutes>5")
    val first = recipients.createRecipient("First", profileSharing = false)
    val second = recipients.createRecipient("Second", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val input = contactInput(first, target, 100)
    CommandController.handle(context, input)
    val pending = sent.single()
    assertTrue(pending.body.contains("another contact in 5 min"))
    CommandController.handle(context, contactInput(first, ACI.from(UUID.randomUUID()), 101))
    assertEquals(1, sent.size)
    GatewayRuntime.failed(context, SignalDatabase.messages.getMessageFor(pending.sentTimeMillis, recipients.self)!!.id)
    val retry = contactInput(first, target, 102)
    CommandController.handle(context, retry)
    assertEquals(2, sent.size)
    GatewayRuntime.sent(context, first.toLong(), sent.last().sentTimeMillis)
    assertTrue(store.invocationSent(retry))
    CommandController.handle(context, retry)
    CommandController.handle(context, contactInput(first, target, 103))
    CommandController.handle(context, contactInput(second, target, 104))
    assertEquals(listOf(first, first, second), sent.map { it.threadRecipient.id })
    verify(exactly = 3) { BlocklistCache.shared.get(false) }
    CommandController.handle(context, incoming(first, body = "!scan", timestamp = 105))
    assertEquals(1, jobs.filterIsInstance<GatewayDmScanRefreshJob>().size)
    store.clearExpired(System.currentTimeMillis() + 300_000)
    CommandController.handle(context, contactInput(first, target, 106))
    assertEquals(5, sent.size)
  }

  @Test fun `contact check skips groups blocked and hidden senders paused automation and secondary devices`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val group = recipients.createGroup(sender)
    CommandController.handle(context, contactInput(sender, target, 100, group.groupId))
    val dm = contactInput(sender, target, 101)
    every { recipients.signalStore.account.isPrimaryDevice } returns false
    CommandController.handle(context, dm)
    every { recipients.signalStore.account.isPrimaryDevice } returns true
    xml = xml.replace("<paused>0", "<paused>1")
    CommandController.handle(context, dm)
    xml = xml.replace("<paused>1", "<paused>0")
    SignalDatabase.recipients.markHidden(sender)
    CommandController.handle(context, dm)
    val blocked = recipients.createRecipient("Blocked")
    val blockedDm = contactInput(blocked, target, 102)
    SignalDatabase.recipients.setBlocked(blocked, true, System.currentTimeMillis())
    CommandController.handle(context, blockedDm)
    assertTrue(sent.isEmpty())
    verify(exactly = 0) { BlocklistCache.shared.get(any()) }
  }

  @Test fun `contact check rechecks for deletion or blocking during the blocklist fetch`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val input = contactInput(sender, target, 100)
    every { BlocklistCache.shared.get(false) } answers {
      SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(input), sender)
      emptySet()
    }
    CommandController.handle(context, input)
    every { BlocklistCache.shared.get(false) } answers {
      SignalDatabase.recipients.setBlocked(sender, true, System.currentTimeMillis())
      emptySet()
    }
    CommandController.handle(context, contactInput(sender, target, 101))
    assertTrue(sent.isEmpty())
  }

  @Test fun `contact check paused during lookup releases the reservation without posting a result`() {
    xml = xml.replace("<contactminutes>0", "<contactminutes>5")
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    every { BlocklistCache.shared.get(false) } answers {
      xml = xml.replace("<paused>0", "<paused>1")
      emptySet()
    }
    val job = GatewayCommandJob(contactInput(sender, target, 100)).apply { setContext(context) }
    assertTrue(job.run().isSuccess)
    assertTrue(sent.isEmpty())

    xml = xml.replace("<paused>1", "<paused>0")
    every { BlocklistCache.shared.get(false) } returns emptySet()
    CommandController.handle(context, contactInput(sender, target, 101))
    assertEquals(sender, sent.single().threadRecipient.id)
  }

  @Test fun `noncontact DM scan is cached first then refreshes all groups exactly once`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    val target = recipients.createRecipient("Applicant")
    val first = recipients.createGroup(admin, target)
    val second = recipients.createGroup(admin, target)
    rename(first, "Alpha"); rename(second, "Beta")
    val input = incoming(admin, body = "!scan")
    assertTrue(CommandController.handle(context, input))
    assertTrue(sent.single().body.contains("Alpha"))
    assertTrue(sent.single().body.contains("Beta"))
    assertTrue(sent.single().body.contains("15 minutes"))
    verify(exactly = 0) { BlocklistCache.shared.get(any()) }
    assertFalse(Recipient.resolved(admin).isProfileSharing)
    val initial = sent.single()
    assertTrue(GatewayRuntime.preservesContact(context, admin.toLong(), initial.sentTimeMillis))
    val initialId = SignalDatabase.messages.getMessageFor(initial.sentTimeMillis, Recipient.self().id)!!.id
    SignalDatabase.messages.markAsSent(initialId)
    GatewayRuntime.sent(context, admin.toLong(), initial.sentTimeMillis)
    assertFalse(GatewayRuntime.preservesContact(context, admin.toLong(), initial.sentTimeMillis))
    onlineBlocklist = setOf(Recipient.resolved(target).requireAci().toString())
    val refresh = jobs.filterIsInstance<GatewayDmScanRefreshJob>().single()
    refresh.setContext(context)
    assertTrue(refresh.run().isSuccess)
    verify(exactly = 1) { BlocklistCache.shared.get(forceRefresh = true) }
    assertEquals(initialId, sent.last().messageToEdit)
    assertEquals(2, sent.last().mentions.count { it.recipientId == target })
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
    CommandController.handle(context, incoming(admin, body = "!scan", timestamp = 101))
    assertTrue(sent.last().body.contains("scan again in"))
    assertEquals(1, jobs.filterIsInstance<GatewayDmScanRefreshJob>().size)
  }

  @Test fun `DM scan names survive transmission in both the cached reply and the refreshed edit`() {
    every { RemoteConfig.maxIncrementalMacsPerEnvelope } returns 10
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    val first = recipients.createRecipient("First Member")
    val second = recipients.createRecipient("Second Member")
    rename(recipients.createGroup(admin, first, second), "Room 🔎")
    cachedBlocklist = setOf(Recipient.resolved(first).requireAci().toString())
    onlineBlocklist = cachedBlocklist!! + Recipient.resolved(second).requireAci().toString()

    fun checkReceived(message: OutgoingMessage): Long {
      val id = SignalDatabase.messages.getMessageFor(message.sentTimeMillis, recipients.self)!!.id
      val outgoing = SignalDatabase.messages.getOutgoingMessage(id)
      val data = DataMessage.ADAPTER.decode(outgoing.toDataMessage().getOrNull()!!.encode())
      val mentions = DataMessageProcessor.getMentions(data.bodyRanges)
      val display = MentionUtil.updateBodyAndMentionsWithDisplayNames(context, data.body!!, mentions).body.toString()
      assertFalse(display.contains('\uFFFC'))
      assertTrue(display.contains("@First Member"))
      if (message.isMessageEdit) assertTrue(display.contains("@Second Member"))
      assertEquals(message.mentions, mentions)
      assertTrue(data.bodyRanges.any { it.style == BodyRange.Style.BOLD })
      assertEquals(DataMessage.ProtocolVersion.MENTIONS.value, data.requiredProtocolVersion)
      return id
    }

    assertTrue(CommandController.handle(context, incoming(admin, body = "!scan")))
    val original = checkReceived(sent.single())
    SignalDatabase.messages.markAsSent(original)
    val refresh = jobs.filterIsInstance<GatewayDmScanRefreshJob>().single().also { it.setContext(context) }
    assertTrue(refresh.run().isSuccess)
    assertEquals(original, sent.last().messageToEdit)
    checkReceived(sent.last())
  }

  @Test fun `default group scan cooldown stays zero and Gateway throttle does not disable scans`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    repeat(2) {
      // False hands the command to the unchanged ordinary group scan path.
      assertFalse(CommandController.handle(context, incoming(admin, group.groupId, "!scan", 100L + it)))
    }
    assertTrue(sent.isEmpty())
  }

  @Test fun `a membership refresh retry does not download the DM blocklist a second time`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    recipients.createGroup(admin)
    CommandController.handle(context, incoming(admin, body = "!scan"))
    sent.forEach {
      SignalDatabase.messages.markAsSent(SignalDatabase.messages.getMessageFor(it.sentTimeMillis, recipients.self)!!.id)
      GatewayRuntime.sent(context, admin.toLong(), it.sentTimeMillis)
    }
    var failOnce = true
    every { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) } answers {
      if (failOnce) { failOnce = false; throw java.io.IOException("Temporary native group read failure") }
    }
    val refresh = jobs.filterIsInstance<GatewayDmScanRefreshJob>().single()
    refresh.setContext(context)
    assertFalse(refresh.run().isSuccess)
    assertTrue(refresh.run().isSuccess)
    verify(exactly = 1) { BlocklistCache.shared.get(forceRefresh = true) }
  }

  private fun contactInput(sender: RecipientId, target: ACI, timestamp: Long, group: GroupId? = null): Long {
    val card = Contact(null, null, emptyList(), emptyList(), emptyList(), null, aci = target.toString())
    return incoming(sender, group, "", timestamp, contacts = listOf(card))
  }
}
