/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.messages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.assistant.jobs.GitHubAutoReplyJob
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobs.SendDeliveryReceiptJob
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.BodyRange
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.GroupContextV2
import java.util.UUID

@Suppress("ClassName")
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DataMessageProcessorTest_gatewayReplies {
  @get:Rule val recipients = RecipientTestRule()
  private val jobs = mutableListOf<Job>()
  private val handled = mutableListOf<MessageRecord>()
  private lateinit var sender: Recipient
  private lateinit var target: Recipient
  private lateinit var room: Recipient
  private lateinit var reply: DataMessage
  private var timestamp = 200L

  @Before fun setUp() {
    every { recipients.signalStore.settings.keepMessagesDuration } returns KeepMessagesDuration.FOREVER
    every { recipients.signalStore.misc.keepViewOnceMessages } returns false
    every { AppDependencies.jobManager.add(any<Job>()) } answers { jobs += firstArg<Job>() }
    every { AppDependencies.jobManager.addAll(any<List<Job>>()) } answers { jobs += firstArg<List<Job>>() }
    every { AppDependencies.jobManager.addFactoryEmptyListener(SendDeliveryReceiptJob.KEY, any()) } returns mockk()
    mockkObject(MessageContentProcessor.Companion)
    every { MessageContentProcessor.handleGv2PreProcessing(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns MessageContentProcessor.Gv2PreProcessResult.GROUP_UP_TO_DATE
    mockkObject(CommandController)
    every { CommandController.handle(any(), any<MessageRecord>(), null) } answers {
      handled += secondArg<MessageRecord>()
      true
    }

    sender = Recipient.resolved(recipients.createRecipient("Admin"))
    target = Recipient.resolved(recipients.createRecipient("Unknown"))
    val group = recipients.createGroup(sender.id, target.id)
    room = Recipient.resolved(group.recipientId)
    SignalDatabase.threads.getOrCreateThreadIdFor(sender)
    SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = target.id, groupId = group.groupId, body = "Original", sentTimeMillis = 100, serverTimeMillis = 100, receivedTimeMillis = 100)
    ).get()
    reply = DataMessage(
      body = "!cleanup",
      groupV2 = GroupContextV2(masterKey = group.masterKey.serialize().toByteString(), revision = 0),
      quote = DataMessage.Quote(id = 100, authorAciBinary = target.requireAci().toByteString(), text = "Untrusted quote text")
    )
  }

  @After fun tearDown() {
    unmockkObject(CommandController)
    unmockkObject(MessageContentProcessor.Companion)
  }

  @Test fun `plain moderation replies keep the validated quote across job restoration`() {
    for (body in listOf("!cleanup", "!blocklist add", "!approve", "!approve 3", "!deny", "!deny 2")) {
      val job = receive(reply.copy(body = body)).single()
      assertTrue(JsonJobData.deserialize(job.serialize()).getBoolean("requires_quote"))
      runRestored(job)
      val received = handled.single() as MmsMessageRecord
      assertEquals(body, received.body)
      val quote = requireNotNull(received.quote)
      assertEquals(target.id, quote.author)
      assertEquals("Original", quote.displayText.toString())
      handled.clear()
    }
  }

  @Test fun `direct replies unrelated commands mixed targets and malformed quotes stay out of both command queues`() {
    val quote = requireNotNull(reply.quote)
    val mention = BodyRange(start = 0, length = 1, mentionAciBinary = target.requireAci().toByteString())
    listOf(
      reply.copy(groupV2 = null),
      reply.copy(body = "!help"),
      reply.copy(body = "!blocklist cleanup"),
      reply.copy(body = "!approve 0"),
      reply.copy(body = "!cleanup @Unknown"),
      reply.copy(bodyRanges = listOf(mention)),
      reply.copy(quote = quote.copy(id = null)),
      reply.copy(quote = quote.copy(id = 0)),
      reply.copy(quote = quote.copy(groupId = ByteArray(32).toByteString()))
    ).forEach { assertTrue(receive(it).isEmpty()) }
  }

  @Test fun `a restored targeted cleanup cannot become bulk cleanup when the quote is absent`() {
    val bulk = receive(reply.copy(quote = null)).single()
    val id = JsonJobData.deserialize(bulk.serialize()).getLong("message")
    runRestored(GatewayCommandJob(id, requiresQuote = true))
    assertTrue(handled.isEmpty())
    runRestored(bulk)
    assertEquals(id, handled.single().id)
  }

  private fun receive(message: DataMessage): List<GatewayCommandJob> {
    jobs.clear()
    timestamp++
    val envelope = Envelope(clientTimestamp = timestamp, serverTimestamp = timestamp, serverGuid = UUID.randomUUID().toString())
    val metadata = EnvelopeMetadata(sender.requireServiceId(), null, 1, true, null, recipients.selfAci, CiphertextMessage.WHISPER_TYPE)
    val thread = if (message.groupV2 == null) sender else room
    DataMessageProcessor.process(ApplicationProvider.getApplicationContext(), sender, thread, envelope, Content(dataMessage = message.copy(timestamp = timestamp)), metadata, timestamp, null, null, OneTimeBatchCache())
    assertTrue(jobs.none { it is GitHubAutoReplyJob })
    return jobs.filterIsInstance<GatewayCommandJob>()
  }

  private fun runRestored(job: GatewayCommandJob) {
    val restored = GatewayCommandJob.Factory().create(job.parameters, job.serialize())
    restored.setContext(ApplicationProvider.getApplicationContext<Application>())
    assertTrue(restored.run().isSuccess)
  }
}
