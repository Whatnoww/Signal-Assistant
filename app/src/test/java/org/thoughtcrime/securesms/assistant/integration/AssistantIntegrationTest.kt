/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.integration

import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import org.signal.core.models.recipients.RecipientId
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.remoteconfig.RemoteConfig
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCache
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistReports
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayPhase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRequest
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.GatewayStore
import org.thoughtcrime.securesms.assistant.github.CommandsSnapshot
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.assistant.jobs.GatewayHelpJob
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.PointerAttachment
import org.thoughtcrime.securesms.contactshare.Contact
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.groups.BlocklistGroupActions
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.groups.v2.processing.GroupsV2StateProcessor
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.messages.OneTimeBatchCache
import org.thoughtcrime.securesms.messages.ReceiptMessageProcessor
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testing.GroupTestingUtils.TestGroupInfo
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.ReceiptMessage
import java.io.File

internal abstract class AssistantIntegrationTest {
  @get:Rule val recipients = RecipientTestRule()
  protected val context get() = RuntimeEnvironment.getApplication()
  protected lateinit var db: JdbcSqliteDatabase
  protected lateinit var store: GatewayStore
  protected lateinit var xml: String
  protected val sent = mutableListOf<OutgoingMessage>()
  protected val jobs = mutableListOf<Job>()
  protected var cachedBlocklist: Set<String>? = emptySet()
  protected var onlineBlocklist: Set<String> = emptySet()

  @Before fun setup() {
    // Keep asynchronous thread trimming out of the captured Gateway job queue.
    every { recipients.signalStore.settings.keepMessagesDuration } returns KeepMessagesDuration.FOREVER
    db = JdbcSqliteDatabase.createInMemory()
    GatewayStore.createSchema(db)
    store = GatewayStore(db)
    xml = templateFile().readText().replace("<minresponsechars>20</minresponsechars>", "<minresponsechars>0</minresponsechars>")
    context.getDatabasePath(GatewayDatabase.NAME).apply { parentFile!!.mkdirs(); createNewFile() }
    mockkObject(GatewayDatabase.Companion)
    every { GatewayDatabase.get(any()) } returns store
    mockkObject(GitHubAutoReply)
    every { GitHubAutoReply.configurationDocument(any(), any()) } answers { CommandDocument.parse(xml) }
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } answers { CommandsSnapshot(xml, xml, null) }
    every { GitHubAutoReply.refreshConfigurationIfDue(any()) } returns false
    mockkObject(BlocklistCache.shared, BlocklistReports.groups)
    every { BlocklistReports.groups.blocklistGroup } returns ""
    every { BlocklistCache.shared.cached() } answers { cachedBlocklist }
    every { BlocklistCache.shared.get(any()) } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    every { BlocklistCache.shared.refresh() } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    mockkStatic(GroupManager::class)
    justRun { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
    justRun { GroupManager.updateGroupFromServer(any(), any(), GroupsV2StateProcessor.LATEST, any()) }
    mockkStatic(MessageSender::class)
    every { MessageSender.send(any(), any(), any(), any(), any(), any()) } answers {
      val message = secondArg<OutgoingMessage>()
      sent += message
      recipients.insertOutgoingMessage(message, thirdArg())
    }
    every { MessageSender.sendAssistantGroupReply(any(), any(), any(), any()) } answers {
      val message = secondArg<OutgoingMessage>()
      sent += message
      recipients.insertOutgoingMessage(message, thirdArg())
    }
    every { AppDependencies.jobManager.add(any<Job>()) } answers { jobs += firstArg<Job>() }
    every { AppDependencies.application } returns context
    every { RemoteConfig.adminDeleteThreshold } returns 86400L
    every { RemoteConfig.regularDeleteThreshold } returns 86400L
  }

  @After fun cleanup() {
    unmockkObject(GitHubBlocklistUpdater)
    unmockkObject(BlocklistGroupActions)
    unmockkStatic(MessageSender::class)
    unmockkStatic(GroupManager::class)
    unmockkStatic(GatewayGroupActions::class)
    unmockkObject(BlocklistCache.shared, BlocklistReports.groups)
    unmockkObject(GitHubAutoReply)
    unmockkObject(GatewayDatabase.Companion)
    context.getDatabasePath(GatewayDatabase.NAME).delete()
    db.close()
  }

  protected fun read(sender: RecipientId, timestamp: Long) {
    val recipient = Recipient.resolved(sender)
    val metadata = EnvelopeMetadata(recipient.requireServiceId(), null, 1, false, null, Recipient.self().requireServiceId(), CiphertextMessage.WHISPER_TYPE)
    val content = Content(receiptMessage = ReceiptMessage(type = ReceiptMessage.Type.READ, timestamp = listOf(timestamp)))
    ReceiptMessageProcessor.process(recipient, Envelope(clientTimestamp = System.currentTimeMillis()), content, metadata, null, OneTimeBatchCache())
  }

  protected fun waitingForResponse(source: TestGroupInfo, room: TestGroupInfo, applicant: RecipientId, promptAt: Long): GatewayRequest {
    configureSource(source)
    val document = CommandDocument.parse(xml)
    val id = source.groupId.toString()
    GatewayConfiguration.ensureRoom(document, id, "Source")
    GatewayConfiguration.set(document, id, "groupid", room.groupId.toString())
    GatewayConfiguration.set(document, id, "enabled", "1")
    GatewayConfiguration.set(document, id, "admin", "1")
    xml = document.toXml()
    val config = GatewayConfiguration.parse(document)
    val request = store.intake(config.groups.getValue(id), Recipient.resolved(applicant).requireAci().toString(), 1, config.defaults, promptAt)
    val promptId = recipients.insertOutgoingMessage(room.recipientId, "Why would you like to join?", promptAt - request.id - 1)
    assertTrue(store.save(request, request.transition(GatewayPhase.WAITING_FOR_RESPONSE) { it.put("promptAt", promptAt).put("promptId", promptId) }))
    return store.request(request.id)!!
  }

  protected fun observe(messageId: Long) = GatewayRuntime.work(context, 0, "", emptyList(), messageId)

  protected fun runHelpEdits() {
    val job = jobs.filterIsInstance<GatewayHelpJob>().last()
    val root = JsonJobData.deserialize(job.serialize()).getLong("root")
    SignalDatabase.messages.markAsSent(root)
    job.setContext(context)
    assertTrue(job.run().isSuccess)
  }

  protected fun image(quoted: Boolean = false): Attachment = PointerAttachment(
    contentType = "image/jpeg", transferState = AttachmentTable.TRANSFER_PROGRESS_PENDING, size = 0, fileName = "photo.jpg",
    cdn = Cdn.CDN_0, location = "123", key = null, iv = null, digest = null, incrementalDigest = null,
    incrementalMacChunkSize = 0, fastPreflightId = null, voiceNote = false, borderless = false, videoGif = false,
    width = 100, height = 100, uploadTimestamp = 0, caption = null, stickerLocator = null, blurHash = null, uuid = null, quote = quoted
  )

  protected fun privateGatewayStatus(admin: RecipientId, group: GroupId, timestamp: Long): String {
    val before = sent.size
    assertTrue(CommandController.handle(context, incoming(admin, group, "!gateway", timestamp)))
    val pages = sent.drop(before)
    assertTrue(pages.isNotEmpty() && pages.all { it.threadRecipient.id == admin })
    return pages.joinToString("\n") { it.body }
  }

  protected fun audienceOf(message: OutgoingMessage): String {
    val id = SignalDatabase.messages.getMessageFor(message.sentTimeMillis, Recipient.self().id)!!.id
    return GatewayAudience.metadata(context, id)
  }

  protected fun quoteFor(messageId: Long): QuoteModel {
    val original = SignalDatabase.messages.getMessageRecord(messageId)
    return QuoteModel(original.dateSent, original.fromRecipient.id, original.body, QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
  }

  protected fun incoming(sender: RecipientId, group: GroupId? = null, body: String, timestamp: Long = 100,
                       quote: QuoteModel? = null, attachments: List<Attachment> = emptyList(), receivedTime: Long = System.currentTimeMillis(), mentions: List<Mention> = emptyList(), previews: List<LinkPreview> = emptyList(), contacts: List<Contact> = emptyList()): Long = SignalDatabase.messages.insertMessageInbox(
    IncomingMessage(type = MessageType.NORMAL, from = sender, sentTimeMillis = timestamp, serverTimeMillis = timestamp,
      receivedTimeMillis = receivedTime, groupId = group, body = body, isUnidentified = true, quote = quote, attachments = attachments, mentions = mentions, linkPreviews = previews, sharedContacts = contacts)
  ).get().messageId

  protected fun acceptConfigurationWrites() {
    every { GitHubAutoReply.updateConfiguration(any(), any()) } answers {
      val latest = CommandDocument.parse(xml)
      secondArg<(CommandDocument) -> Boolean>().invoke(latest)
      xml = latest.toXml()
    }
  }

  protected fun configureSource(group: TestGroupInfo) {
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_SOURCE_ID_HEX", group.groupId.toString())
  }
  protected fun update(id: String, field: String, value: String) {
    val document = CommandDocument.parse(xml)
    GatewayConfiguration.set(document, id, field, value)
    xml = document.toXml()
  }
  protected fun rename(group: TestGroupInfo, name: String) {
    val current = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, current.copy(title = name), null)
  }
  protected fun demote(group: TestGroupInfo, member: RecipientId) {
    val current = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(member).requireAci().toByteString()
    SignalDatabase.groups.update(group.groupId, current.copy(members = current.members.map { if (it.aciBytes == aci) it.copy(role = Member.Role.DEFAULT) else it }), null)
  }
  protected fun templateFile(path: String = "gateway/gateway.template.xml"): File = listOf(File("docs/$path"), File("../docs/$path")).first { it.exists() }
}
