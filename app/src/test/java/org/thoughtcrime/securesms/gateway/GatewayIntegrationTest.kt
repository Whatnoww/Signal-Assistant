/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gateway

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.ServiceId.PNI
import org.signal.core.models.recipients.RecipientId
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.remoteconfig.RemoteConfig
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedApproveMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedBannedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.signal.storageservice.storage.protos.groups.local.DecryptedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedPendingMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedPendingMemberRemoval
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.signal.storageservice.storage.protos.groups.local.EnabledState
import org.signal.network.exceptions.NonSuccessfulResponseCodeException
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.PointerAttachment
import org.thoughtcrime.securesms.contactshare.Contact
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.github.CommandDocument
import org.thoughtcrime.securesms.github.CommandReply
import org.thoughtcrime.securesms.github.CommandsSnapshot
import org.thoughtcrime.securesms.github.GitHubAutoReply
import org.thoughtcrime.securesms.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.groups.BlocklistGroupActions
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.groups.v2.processing.GroupsV2StateProcessor
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.lifespanMillis
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.jobs.GatewayDmScanRefreshJob
import org.thoughtcrime.securesms.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.jobs.GatewayRequestPollJob
import org.thoughtcrime.securesms.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.jobs.GatewayHelpJob
import org.thoughtcrime.securesms.jobs.GitHubAutoReplyJob
import org.thoughtcrime.securesms.jobs.PushGroupSendJob
import org.thoughtcrime.securesms.jobs.protos.AdminDeleteJobData
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.messages.DataMessageProcessor
import org.thoughtcrime.securesms.messages.GroupSendUtil
import org.thoughtcrime.securesms.messages.OneTimeBatchCache
import org.thoughtcrime.securesms.messages.ReceiptMessageProcessor
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.thoughtcrime.securesms.util.MessageConstraintsUtil
import org.thoughtcrime.securesms.util.toDataMessage
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.BodyRange
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.ReceiptMessage
import java.io.File
import java.util.Optional
import java.util.UUID
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class GatewayIntegrationTest {
  @get:Rule val recipients = RecipientTestRule()
  private val context get() = RuntimeEnvironment.getApplication()
  private lateinit var db: JdbcSqliteDatabase
  private lateinit var store: GatewayStore
  private lateinit var xml: String
  private val sent = mutableListOf<OutgoingMessage>()
  private val jobs = mutableListOf<Job>()
  private var cachedBlocklist: Set<String>? = emptySet()
  private var onlineBlocklist: Set<String> = emptySet()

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
    mockkObject(GroupTable.Companion)
    every { GroupTable.blocklistReportGroup() } returns ""
    every { GroupTable.getCachedBlocklist() } answers { cachedBlocklist }
    every { GroupTable.getBlocklist(any()) } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    every { GroupTable.refreshBlocklist() } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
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
    unmockkObject(GroupTable.Companion)
    unmockkObject(GitHubAutoReply)
    unmockkObject(GatewayDatabase.Companion)
    context.getDatabasePath(GatewayDatabase.NAME).delete()
    db.close()
  }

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
    assertTrue(GatewayController.handle(context, request))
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
    GatewayController.handle(context, request)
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
    GatewayController.handle(context, incoming(member, group.groupId, "!aci \uFFFC", mentions = mention))
    GatewayController.handle(context, incoming(admin, null, "!aci \uFFFC", 101, mentions = mention))
    GatewayController.handle(context, incoming(admin, group.groupId, "!aci @Member", 102))
    GatewayController.handle(context, incoming(admin, group.groupId, "!aci \uFFFC", 103, mentions = listOf(Mention(outsider, 5, 1))))
    val doc = CommandDocument.parse(xml)
    doc.setCommandsActive("!aci", false)
    xml = doc.toXml()
    GatewayController.handle(context, incoming(admin, group.groupId, "!aci \uFFFC", 104, mentions = mention))
    assertTrue(sent.isEmpty())
  }

  @Test fun `cleanup removes explicitly unregistered full members and clears native bans only in the invoking group`() {
    xml = templateFile("commands/commands.template.xml").readText()
    val admin = recipients.createRecipient("Admin")
    val active = recipients.createRecipient("Active")
    val unknown = recipients.createRecipient("Unknown registration")
    val gone = recipients.createRecipient("Gone")
    val goneAdmin = recipients.createRecipient("Gone admin")
    val group = recipients.createGroup(admin, active, unknown, gone, goneAdmin)
    val other = recipients.createGroup(admin, gone)
    demote(group, gone)
    val banned = setOf(ACI.from(UUID.randomUUID()), PNI.from(UUID.randomUUID()))
    setBans(group, banned)
    setBans(other, banned)
    val history = incoming(gone, group.groupId, "Previous message", System.currentTimeMillis() - 1000)
    SignalDatabase.recipients.writableDatabase.execSQL(
      "UPDATE ${RecipientTable.TABLE_NAME} SET ${RecipientTable.REGISTERED}=? WHERE ${RecipientTable.ID}=?",
      arrayOf(RecipientTable.RegisteredState.UNKNOWN.id, unknown.toLong())
    )
    SignalDatabase.recipients.markUnregistered(listOf(gone, goneAdmin))
    val removed = setOf(gone, goneAdmin).map { Recipient.resolved(it).requireAci() }.toSet()
    mockCleanup(group)
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, removed, banned, false, any()) }
    val updated = SignalDatabase.groups.requireGroup(group.groupId)
    assertTrue(updated.requireV2GroupProperties().bannedMembers.isEmpty())
    assertTrue(updated.isAdmin(Recipient.resolved(admin)))
    assertTrue(updated.isAdmin(Recipient.self()))
    assertTrue(updated.memberLevel(Recipient.resolved(active)).isInGroup)
    assertTrue(updated.memberLevel(Recipient.resolved(unknown)).isInGroup)
    val untouched = SignalDatabase.groups.requireGroup(other.groupId)
    assertEquals(banned, untouched.requireV2GroupProperties().bannedMembers)
    assertTrue(untouched.memberLevel(Recipient.resolved(gone)).isInGroup)
    assertFalse(SignalDatabase.messages.getMessageRecord(history).isRemoteDelete)
    assertTrue(jobs.none { it is AdminDeleteSendJob })
    assertEquals(admin, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("2 unregistered") && sent.single().body.contains("2 group bans"))
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup", 101)))
    assertTrue(sent.last().body.contains("No unregistered"))
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
  }

  @Test fun `plain cleanup stays silent even when removing only one unregistered member with no bans`() {
    val admin = recipients.createRecipient("Admin")
    val gone = recipients.createRecipient("Gone")
    val group = recipients.createGroup(admin, gone)
    val removed = setOf(Recipient.resolved(gone).requireAci())
    SignalDatabase.recipients.markUnregistered(gone)
    mockCleanup(group)
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, removed, emptySet(), false, any()) }
    assertEquals(admin, sent.single().threadRecipient.id)
  }

  @Test fun `cleanup with a mention removes only that member and admin deletes only eligible messages in that thread`() {
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Target")
    val gone = recipients.createRecipient("Gone")
    val group = recipients.createGroup(admin, target, gone)
    val other = recipients.createGroup(admin, target)
    demote(group, target)
    val banned = setOf(ACI.from(UUID.randomUUID()))
    setBans(group, banned)
    SignalDatabase.recipients.markUnregistered(gone)
    val now = System.currentTimeMillis()
    every { recipients.signalStore.misc.estimatedServerTime } returns now
    val text = incoming(target, group.groupId, "Text", now - 1000)
    val media = incoming(target, group.groupId, "Picture", now - 2000, attachments = listOf(image()))
    val deleted = incoming(target, group.groupId, "Deleted", now - 3000)
    SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(deleted), target)
    val original = incoming(target, group.groupId, "Original", now - 8000)
    val edited = SignalDatabase.messages.insertEditMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = target, groupId = group.groupId, sentTimeMillis = now - 7000,
        serverTimeMillis = now - 7000, receivedTimeMillis = now, body = "Edited"),
      SignalDatabase.messages.getMessageRecord(original) as MmsMessageRecord
    ).get().messageId
    val previousDay = incoming(target, group.groupId, "Previous day", now - 36.hours.inWholeMilliseconds)
    val previousDayRecord = SignalDatabase.messages.getMessageRecord(previousDay)
    assertFalse(MessageConstraintsUtil.isValidAdminDeleteSend(previousDayRecord, now, isAdmin = true, isResend = false))
    val eligible = listOf(previousDay, edited, media, text)
    val keep = listOf(
      incoming(target, group.groupId, "At cleanup cutoff", now - 48.hours.inWholeMilliseconds),
      incoming(target, group.groupId, "Expired", now - 60.hours.inWholeMilliseconds),
      incoming(admin, group.groupId, "Someone else", now - 4000),
      incoming(target, other.groupId, "Different group", now - 5000),
      incoming(target, null, "Private", now - 6000)
    )
    mockCleanup(group)
    val command = incoming(admin, group.groupId, "!cleanup \uFFFC", now, mentions = listOf(Mention(target, 9, 1)))
    val removed = setOf(Recipient.resolved(target).requireAci())
    val threadId = SignalDatabase.messages.getMessageRecord(command).threadId
    assertEquals(eligible, SignalDatabase.messages.getAdminDeleteCandidateIds(threadId, target, now - 48.hours.inWholeMilliseconds))
    assertTrue(GatewayController.handle(context, command))
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, removed, emptySet(), true, any()) }
    val updated = SignalDatabase.groups.requireGroup(group.groupId)
    assertFalse(updated.memberLevel(Recipient.resolved(target)).isInGroup)
    assertTrue(updated.memberLevel(Recipient.resolved(gone)).isInGroup)
    assertEquals(banned, updated.requireV2GroupProperties().bannedMembers)
    assertTrue(SignalDatabase.groups.requireGroup(other.groupId).memberLevel(Recipient.resolved(target)).isInGroup)
    val deleteJobs = jobs.filterIsInstance<AdminDeleteSendJob>()
    val deletes = deleteJobs.map { AdminDeleteJobData.ADAPTER.decode(it.serialize()!!) }
    assertEquals(sent.single().body, eligible, deletes.map { it.messageId })
    assertTrue(deleteJobs.all { it.lifespanMillis == 24.hours.inWholeMilliseconds })
    assertTrue(deletes.all { target.toLong() !in it.recipientIds && admin.toLong() in it.recipientIds })
    eligible.forEach { assertTrue(SignalDatabase.messages.getMessageRecord(it).isRemoteDelete) }
    (keep + command).forEach { assertFalse(SignalDatabase.messages.getMessageRecord(it).isRemoteDelete) }
    assertEquals(admin, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("4 eligible messages"))
  }

  @Test fun `cleanup replies delete eligible messages only from the quoted author even after removal and preserve bans`() {
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Unknown")
    val former = recipients.createRecipient("Unknown")
    val group = recipients.createGroup(admin, target)
    val other = recipients.createGroup(admin, former)
    val bans = setOf(Recipient.resolved(former).requireAci())
    setBans(group, bans)
    mockCleanup(group)
    val now = System.currentTimeMillis()
    every { recipients.signalStore.misc.estimatedServerTime } returns now
    val currentPost = incoming(target, group.groupId, "First post", now - 1000)
    val formerPost = incoming(former, group.groupId, "Second post", now - 2000, attachments = listOf(image()))
    val another = incoming(former, group.groupId, "Older post", now - 36.hours.inWholeMilliseconds)
    val expired = incoming(former, group.groupId, "Expired", now - 49.hours.inWholeMilliseconds)
    val elsewhere = incoming(former, other.groupId, "Another group", now - 3000)
    fun cleanup(id: Long, at: Long) = GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup", at, quote = quoteFor(id)))
    assertTrue(cleanup(formerPost, now))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertEquals(setOf(formerPost, another), jobs.filterIsInstance<AdminDeleteSendJob>().map { AdminDeleteJobData.ADAPTER.decode(it.serialize()!!).messageId }.toSet())
    assertTrue(sent.single().body.contains("2 eligible messages"))
    assertFalse(SignalDatabase.messages.getMessageRecord(currentPost).isRemoteDelete)

    assertTrue(cleanup(currentPost, now + 1))
    val removed = setOf(Recipient.resolved(target).requireAci())
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, removed, emptySet(), true, any()) }
    val state = SignalDatabase.groups.requireGroup(group.groupId)
    assertFalse(state.memberLevel(Recipient.resolved(target)).isInGroup)
    assertEquals(bans, state.requireV2GroupProperties().bannedMembers)
    assertTrue(SignalDatabase.messages.getMessageRecord(currentPost).isRemoteDelete)
    listOf(expired, elsewhere).forEach { assertFalse(SignalDatabase.messages.getMessageRecord(it).isRemoteDelete) }
    assertTrue(sent.all { it.threadRecipient.id == admin })
  }

  @Test fun `invalid cleanup replies cannot clear bans or select a different member`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    val other = recipients.createGroup(admin, member)
    demote(group, member)
    val bans = setOf(ACI.from(UUID.randomUUID()))
    setBans(group, bans)
    mockCleanup(group)
    val post = incoming(member, group.groupId, "Message", 10)
    val quote = quoteFor(post)
    fun invoke(id: Long) = assertTrue(GatewayController.handle(context, id))
    invoke(incoming(member, group.groupId, "!cleanup", 11, quote = quote))
    invoke(incoming(admin, group.groupId, "!cleanup", 12, quote = quoteFor(incoming(member, other.groupId, "Elsewhere", 13))))
    invoke(incoming(admin, group.groupId, "!cleanup", 14, quote = QuoteModel(1234, member, "Missing", QuoteMissingState.Original, null, null, QuoteModel.Type.NORMAL, null)))
    invoke(incoming(admin, group.groupId, "!cleanup \uFFFC", 15, quote = quote, mentions = listOf(Mention(member, 9, 1))))
    invoke(incoming(admin, group.groupId, "!cleanup", 16, quote = quoteFor(recipients.insertOutgoingMessage(group.recipientId, "Assistant", 17))))
    SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(post), member)
    invoke(incoming(admin, group.groupId, "!cleanup", 18, quote = quote))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertEquals(bans, SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().bannedMembers)
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  @Test fun `cleanup selects the last 48 hours once by server time and keeps normal retries near the cutoff`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Target")
    val group = recipients.createGroup(admin, target)
    val now = System.currentTimeMillis()
    val cutoff = now - 48.hours.inWholeMilliseconds
    fun insert(sent: Long, server: Long) = SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = target, groupId = group.groupId, sentTimeMillis = sent,
        serverTimeMillis = server, receivedTimeMillis = now, body = "Clock skew")
    ).get().messageId
    val expired = insert(now - 1000, cutoff)
    val justInside = insert(now - 2000, cutoff + 1)
    val eligible = insert(cutoff - 1000, cutoff + 60000)
    val command = incoming(admin, group.groupId, "!cleanup \uFFFC", now, mentions = listOf(Mention(target, 9, 1)))
    every { recipients.signalStore.misc.estimatedServerTime } returnsMany listOf(now, now + 1)
    mockCleanup(group)
    assertTrue(GatewayController.handle(context, command))
    val deletes = jobs.filterIsInstance<AdminDeleteSendJob>()
    assertEquals(listOf(justInside, eligible), deletes.map { AdminDeleteJobData.ADAPTER.decode(it.serialize()!!).messageId })
    assertEquals(24.hours.inWholeMilliseconds, deletes.first().lifespanMillis)
    assertFalse(SignalDatabase.messages.getMessageRecord(expired).isRemoteDelete)
  }

  @Test fun `cleanup rejects non-admins DMs malformed targets and missing Assistant permissions`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val outsider = recipients.createRecipient("Outsider")
    val group = recipients.createGroup(admin, member)
    demote(group, member)
    setBans(group, setOf(ACI.from(UUID.randomUUID())))
    mockCleanup(group)
    fun invoke(id: Long) = assertTrue(GatewayController.handle(context, id))
    invoke(incoming(member, group.groupId, "!cleanup"))
    invoke(incoming(member, group.groupId, "!cleanup \uFFFC", 101, mentions = listOf(Mention(admin, 9, 1))))
    invoke(incoming(admin, null, "!cleanup", 102))
    assertTrue(sent.isEmpty())
    invoke(incoming(admin, group.groupId, "!cleanup @member", 103))
    listOf(outsider, admin, recipients.self).forEachIndexed { index, target ->
      invoke(incoming(admin, group.groupId, "!cleanup \uFFFC", 104L + index, mentions = listOf(Mention(target, 9, 1))))
    }
    demote(group, recipients.self)
    invoke(incoming(admin, group.groupId, "!cleanup", 107))
    assertTrue(sent.last().body.contains("admin rights"))
    assertTrue(sent.all { it.threadRecipient.id == admin })
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  @Test fun `cleanup rechecks registration permissions and the original command before applying a change`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    val aci = Recipient.resolved(member).requireAci()
    val original = incoming(member, group.groupId, "Keep me", System.currentTimeMillis() - 2000)
    SignalDatabase.recipients.markUnregistered(member)
    var beforeCommit: () -> Unit = { SignalDatabase.recipients.markRegistered(member, aci) }
    mockCleanup(group) { beforeCommit() }
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).memberLevel(Recipient.resolved(member)).isInGroup)
    fun command(time: Long) = incoming(admin, group.groupId, "!cleanup \uFFFC", time, mentions = listOf(Mention(member, 9, 1)))
    val cancelled = command(101)
    beforeCommit = { SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(cancelled), admin) }
    assertTrue(GatewayController.handle(context, cancelled))
    beforeCommit = { demote(group, admin) }
    assertTrue(GatewayController.handle(context, command(102)))
    verify(exactly = 3) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).memberLevel(Recipient.resolved(member)).isInGroup)
    assertFalse(SignalDatabase.messages.getMessageRecord(original).isRemoteDelete)
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  @Test fun `cleanup can clear just the bans and honors the XML switch and pause`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val banned = setOf(ACI.from(UUID.randomUUID()))
    setBans(group, banned)
    mockCleanup(group)
    val enabled = xml
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!cleanup", false)
    xml = document.toXml()
    assertFalse("group-cleanup" in GatewayController.adminReferenceScopes(document))
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    xml = enabled.replace("<paused>0</paused>", "<paused>1</paused>")
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup", 101)))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    xml = enabled
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!cleanup", 102)))
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, emptySet(), banned, false, any()) }
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().bannedMembers.isEmpty())
  }

  @Test fun `a local admin can clean up listed current and former authors in one group without changing bans`() {
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val admin = recipients.createRecipient("Admin")
    val first = recipients.createRecipient("First")
    val second = recipients.createRecipient("Second")
    val former = recipients.createRecipient("Former")
    val keep = recipients.createRecipient("Keep")
    val group = recipients.createGroup(admin, first, second, keep)
    val other = recipients.createGroup(admin, first, former)
    val bans = setOf(Recipient.resolved(former).requireAci())
    setBans(group, bans)
    mockCleanup(group)
    val now = System.currentTimeMillis()
    every { recipients.signalStore.misc.estimatedServerTime } returns now
    val retain = listOf(
      incoming(keep, group.groupId, "Unlisted", now - 1000),
      incoming(admin, group.groupId, "Invoker", now - 2000),
      incoming(former, group.groupId, "Expired", now - 48.hours.inWholeMilliseconds),
      incoming(former, other.groupId, "Other group", now - 3000),
      incoming(first, null, "Private", now - 4000)
    )
    val eligible = listOf(
      incoming(former, group.groupId, "Former", now - 48.hours.inWholeMilliseconds + 1),
      incoming(second, group.groupId, "Media", now - 8000, attachments = listOf(image())),
      incoming(first, group.groupId, "First", now - 7000),
      incoming(former, group.groupId, "More", now - 5000)
    )
    val members = setOf(Recipient.resolved(first).requireAci(), Recipient.resolved(second).requireAci())
    cachedBlocklist = setOf(Recipient.resolved(keep).requireAci().toString())
    onlineBlocklist = (members + bans + Recipient.self().requireAci() + Recipient.resolved(admin).requireAci()).map { it.toString() }.toSet()
    val command = incoming(admin, group.groupId, "!blocklist cleanup", now)
    assertTrue(GatewayController.handle(context, command))
    verify(exactly = 1) { GroupTable.refreshBlocklist() }
    verify(exactly = 1) { GatewayGroupActions.applyAdminCleanup(context, group.groupId, members, emptySet(), true, any()) }
    val updated = SignalDatabase.groups.requireGroup(group.groupId)
    assertEquals(bans, updated.requireV2GroupProperties().bannedMembers)
    assertTrue(updated.memberLevel(Recipient.resolved(keep)).isInGroup)
    assertTrue(SignalDatabase.groups.requireGroup(other.groupId).memberLevel(Recipient.resolved(first)).isInGroup)
    assertEquals(eligible, jobs.filterIsInstance<AdminDeleteSendJob>().map { AdminDeleteJobData.ADAPTER.decode(it.serialize()!!).messageId })
    (retain + command).forEach { assertFalse(SignalDatabase.messages.getMessageRecord(it).isRemoteDelete) }
    assertEquals(admin, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("2 blocklisted members"))
    assertTrue(sent.single().body.contains("4 eligible messages"))
  }

  @Test fun `blocklist cleanup without current matches still deletes former authors and ignores already deleted messages`() {
    justRun { AppDependencies.jobManager.cancelAllInQueue(any()) }
    val admin = recipients.createRecipient("Admin")
    val former = recipients.createRecipient("Former")
    val group = recipients.createGroup(admin)
    mockCleanup(group)
    val now = System.currentTimeMillis()
    every { recipients.signalStore.misc.estimatedServerTime } returns now
    val post = incoming(former, group.groupId, "Former", now - 1000)
    onlineBlocklist = setOf(Recipient.resolved(former).requireAci().toString())
    repeat(2) { assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!blocklist cleanup", now + it))) }
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertEquals(post, AdminDeleteJobData.ADAPTER.decode(jobs.filterIsInstance<AdminDeleteSendJob>().single().serialize()!!).messageId)
    assertTrue(sent.first().body.contains("1 eligible message"))
    assertTrue(sent.last().body.contains("0 eligible messages"))
  }

  @Test fun `blocklist cleanup rejects DMs replies nonadmins and disabled commands before downloading the list`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(admin, member)
    demote(group, member)
    mockCleanup(group)
    val quoted = quoteFor(incoming(member, group.groupId, "Post", 10))
    val body = "!blocklist cleanup"
    GatewayController.handle(context, incoming(member, group.groupId, body, 11))
    GatewayController.handle(context, incoming(admin, null, body, 12))
    GatewayController.handle(context, incoming(admin, group.groupId, body, 13, quote = quoted))
    GatewayController.handle(context, incoming(admin, group.groupId, "$body @name", 14))
    val enabled = xml
    listOf("!blocklist", "!cleanup").forEachIndexed { index, trigger ->
      val document = CommandDocument.parse(enabled)
      document.setCommandsActive(trigger, false)
      xml = document.toXml()
      assertFalse("group-blocklist-cleanup" in GatewayController.adminReferenceScopes(document))
      GatewayController.handle(context, incoming(admin, group.groupId, body, 15L + index))
    }
    xml = enabled.replace("<paused>0</paused>", "<paused>1</paused>")
    GatewayController.handle(context, incoming(admin, group.groupId, body, 17))
    xml = enabled
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    GatewayController.handle(context, incoming(admin, group.groupId, body, 18))
    assertTrue(sent.isEmpty())
    xml = enabled
    demote(group, recipients.self)
    GatewayController.handle(context, incoming(admin, group.groupId, body, 19))
    assertTrue(sent.single().body.contains("admin rights"))
    verify(exactly = 0) { GroupTable.refreshBlocklist() }
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  @Test fun `blocklist cleanup stops on a failed refresh or changes to the list or admin role under lock`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Target")
    val group = recipients.createGroup(admin, target)
    val now = System.currentTimeMillis()
    every { recipients.signalStore.misc.estimatedServerTime } returns now
    val post = incoming(target, group.groupId, "Preserve", now - 1000)
    onlineBlocklist = setOf(Recipient.resolved(target).requireAci().toString())
    cachedBlocklist = onlineBlocklist
    var beforeCommit: () -> Unit = { cachedBlocklist = emptySet() }
    mockCleanup(group) { beforeCommit() }
    fun invoke(time: Long) = GatewayController.handle(context, incoming(admin, group.groupId, "!blocklist cleanup", time))
    every { GroupTable.refreshBlocklist() } returns null
    assertTrue(invoke(now))
    assertTrue(sent.single().body.contains("Could not refresh"))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    every { GroupTable.refreshBlocklist() } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    assertTrue(invoke(now + 1))
    beforeCommit = { demote(group, admin) }
    assertTrue(invoke(now + 2))
    verify(exactly = 2) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).memberLevel(Recipient.resolved(target)).isInGroup)
    assertFalse(SignalDatabase.messages.getMessageRecord(post).isRemoteDelete)
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  private fun setBans(group: RecipientTestRule.TestGroupInfo, bans: Set<ServiceId>) {
    val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, state.copy(bannedMembers = bans.map { DecryptedBannedMember(serviceIdBytes = it.toByteString(), timestamp = 1) }), null)
  }

  private fun mockCleanup(group: RecipientTestRule.TestGroupInfo, beforeCommit: () -> Unit = {}) {
    mockkStatic(GatewayGroupActions::class)
    every { GatewayGroupActions.applyAdminCleanup(any(), group.groupId, any(), any(), any(), any()) } answers {
      val members = arg<Set<ACI>>(2)
      val bans = arg<Set<ServiceId>>(3)
      val guard = arg<Runnable>(5)
      guard.run()
      beforeCommit()
      guard.run()
      val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
      SignalDatabase.groups.update(group.groupId, state.copy(
        members = state.members.filterNot { ACI.parseOrNull(it.aciBytes) in members },
        bannedMembers = state.bannedMembers.filterNot { ServiceId.parseOrNull(it.serviceIdBytes) in bans }
      ), null, gatewayManualRemovals = members.map { it.toString() }.toSet())
    }
  }

  @Test fun `blocklist admins in an unrelated group can add admins and regular members and get private confirmation`() {
    val admin = recipients.createRecipient("Reporting admin", profileSharing = false)
    val target = recipients.createRecipient("New admin")
    val other = recipients.createRecipient("New member")
    val source = recipients.createGroup(admin, target, other)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, any(), any()) } answers {
      arg<Runnable>(5).run()
      val member = arg<Recipient>(2)
      val role = if (arg<Boolean>(4)) Member.Role.ADMINISTRATOR else Member.Role.DEFAULT
      val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
      SignalDatabase.groups.update(report.groupId, current.copy(members = current.members + DecryptedMember(aciBytes = member.requireAci().toByteString(), role = role)), null)
    }

    val request = blocklistInput(admin, source.groupId, target, admin = true)
    assertTrue(GatewayController.handle(context, request))
    assertTrue(sent.single().body.contains("No spam report"))
    assertTrue(SignalDatabase.groups.requireGroup(report.groupId).isAdmin(Recipient.resolved(target)))
    assertTrue(GatewayController.handle(context, blocklistInput(admin, source.groupId, other, timestamp = 101)))
    assertTrue(sent.last().body.contains("Added as a member"))
    assertFalse(SignalDatabase.groups.requireGroup(report.groupId).isAdmin(Recipient.resolved(other)))
    assertTrue(sent.all { it.threadRecipient.id == admin })
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 102))
    verify(exactly = 2) { BlocklistGroupActions.apply(any(), report.groupId, any(), any(), any(), any()) }
  }

  @Test fun `blocklist command alerts all shared groups except the report group and excludes the mentioned member even in isolation`() {
    val target = recipients.createRecipient("Reported Member")
    val aci = Recipient.resolved(target).requireAci()
    val admin = recipients.createRecipient("Admin")
    val peer = recipients.createRecipient("Member")
    val other = recipients.createRecipient("Other")
    val report = recipients.createGroup(target, admin)
    val first = recipients.createGroup(target, admin, peer)
    val second = recipients.createGroup(target, other)
    demote(first, peer)
    demote(second, target)
    recipients.createGroup(admin, peer)
    recipients.createGroup(target) // No eligible viewers.
    SignalDatabase.groups.setMember(recipients.createGroup(target, admin, other).groupId, false)
    val readOnly = recipients.createGroup(target, admin)
    demote(readOnly, recipients.self)
    val readOnlyState = SignalDatabase.groups.requireGroup(readOnly.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(readOnly.groupId, readOnlyState.copy(isAnnouncementGroup = EnabledState.ENABLED), null)
    configureSource(first)
    update(first.groupId.toString(), "isolateusers", "1")
    every { RemoteConfig.maxIncrementalMacsPerEnvelope } returns 10
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns true
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    val change = DecryptedGroupChange(revision = 42, newMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, change, GroupTable.AciReportingGroups("", report.groupId.toString()), aci)

    val alerts = sent.filter { it.threadRecipient.id != report.recipientId }
    val viewers = mapOf(first.recipientId to setOf(admin, peer), second.recipientId to setOf(other))
    assertEquals(2, alerts.size)
    assertEquals(viewers.keys, alerts.map { it.threadRecipient.id }.toSet())
    verify(exactly = 2) { MessageSender.sendAssistantGroupReply(any(), any(), any(), any()) }
    for (alert in alerts) {
      val metadata = audienceOf(alert)
      val expected = viewers.getValue(alert.threadRecipient.id)
      assertEquals(expected, GatewayAudience.targets(context, metadata, alert.threadRecipient))
      val id = SignalDatabase.messages.getMessageFor(alert.sentTimeMillis, recipients.self)!!.id
      GatewayAudience.prepareReceipts(context, id)
      assertEquals(expected, SignalDatabase.groupReceipts.getGroupReceiptInfo(id).map { it.recipientId }.toSet())
      mockkStatic(ProfileKeyUtil::class) {
        every { ProfileKeyUtil.getSelfProfileKey() } returns ProfileKey(ByteArray(32) { 1 })
        val data = SignalDatabase.messages.getOutgoingMessage(id).toDataMessage().getOrNull()!!
        val mentions = DataMessageProcessor.getMentions(data.bodyRanges)
        assertEquals(listOf(Mention(target, 9, 1)), mentions)
        val displayed = MentionUtil.updateBodyAndMentionsWithDisplayNames(context, data.body!!, mentions).body.toString()
        assertEquals("!!! User @Reported Member has been added to the blocklist!!!", displayed)
      }
      GatewayRuntime.sent(context, alert.threadRecipient.id.toLong(), alert.sentTimeMillis, id)
      assertEquals(metadata, GatewayAudience.metadata(context, id))
    }

    val firstAlert = alerts.single { it.threadRecipient.id == first.recipientId }
    val original = audienceOf(firstAlert)
    val state = SignalDatabase.groups.requireGroup(first.groupId).requireV2GroupProperties().decryptedGroup
    val changed = state.members.filter { it.aciBytes != Recipient.resolved(peer).requireAci().toByteString() } +
      DecryptedMember(aciBytes = Recipient.resolved(other).requireAci().toByteString())
    SignalDatabase.groups.update(first.groupId, state.copy(members = changed), null)
    assertEquals(setOf(admin), GatewayAudience.targets(context, original, firstAlert.threadRecipient))
    SignalDatabase.groups.update(first.groupId, state.copy(members = changed.filter { it.aciBytes != aci.toByteString() }), null)
    assertTrue(GatewayAudience.targets(context, original, firstAlert.threadRecipient).isEmpty())
  }

  @Test fun `blocklist alerts require both a regular command admission and a successful new report`() {
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val admin = recipients.createRecipient("Admin")
    val report = recipients.createGroup(admin)
    val shared = recipients.createGroup(target, admin)
    val groups = GroupTable.AciReportingGroups("", report.groupId.toString())
    val member = DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)
    val admission = DecryptedGroupChange(newMembers = listOf(member))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns false
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, admission, groups, aci)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns true
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, admission, groups)
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, admission.copy(newMembers = listOf(member.copy(role = Member.Role.ADMINISTRATOR))), groups, aci)
    verify(exactly = 2) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
    assertTrue(sent.none { it.threadRecipient.id == shared.recipientId })
    verify(exactly = 0) { MessageSender.sendAssistantGroupReply(any(), any(), any(), any()) }
  }

  @Test fun `blocklist command approval warns only about the person selected even in a mixed update`() {
    val target = recipients.createRecipient("Applicant")
    val other = recipients.createRecipient("Other")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(target, other)
    val shared = recipients.createGroup(target, other)
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(any()) } returns true
    val change = DecryptedGroupChange(
      newMembers = listOf(DecryptedMember(aciBytes = Recipient.resolved(other).requireAci().toByteString())),
      promoteRequestingMembers = listOf(DecryptedApproveMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT))
    )
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, change, GroupTable.AciReportingGroups("", report.groupId.toString()), aci)
    verify(exactly = 2) { GitHubBlocklistUpdater.appendAci(any()) }
    val warning = sent.single { it.threadRecipient.id == shared.recipientId }
    assertEquals(target, warning.mentions.single().recipientId)
    assertEquals(setOf(other), GatewayAudience.targets(context, audienceOf(warning), warning.threadRecipient))
  }

  @Test fun `blocklist invitation alerts wait for acceptance and a cancelled invitation never authorizes a later manual invite`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(admin)
    val shared = recipients.createGroup(target, admin)
    val groups = GroupTable.AciReportingGroups("", report.groupId.toString())
    val invite = DecryptedGroupChange(newPendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val cancel = DecryptedGroupChange(deletePendingMembers = listOf(DecryptedPendingMemberRemoval(serviceIdBytes = aci.toByteString())))
    val join = DecryptedGroupChange(promotePendingMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns true
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, invite, groups, aci)
    assertTrue(sent.isEmpty())
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, cancel, groups)
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, invite, groups)
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, join, groups)
    assertTrue(sent.none { it.threadRecipient.id == shared.recipientId })

    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, invite, groups, aci)
    every { GatewayDatabase.get(any()) } returns GatewayStore(db)
    SignalDatabase.groups.reportAciBlocklistChange(report.groupId, join.copy(revision = 2), groups)
    val alert = sent.single { it.threadRecipient.id == shared.recipientId }
    assertEquals(setOf(admin), GatewayAudience.targets(context, audienceOf(alert), alert.threadRecipient))
    assertFalse(store.takeBlocklistInvite(report.groupId.toString(), aci.toString()))
  }

  @Test fun `only a reporting admin can add the quoted author as a regular blocklist member`() {
    val admin = recipients.createRecipient("Reporting admin")
    val local = recipients.createRecipient("Local admin")
    val target = recipients.createRecipient("Unknown")
    val source = recipients.createGroup(admin, local, target)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) } answers {
      arg<Runnable>(5).run()
      assertEquals(target, arg<Recipient>(2).id)
      val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
      val member = DecryptedMember(aciBytes = arg<Recipient>(2).requireAci().toByteString(), role = Member.Role.DEFAULT)
      SignalDatabase.groups.update(report.groupId, current.copy(members = current.members + member), null)
    }
    val first = incoming(local, source.groupId, "Other user", 100)
    val quoted = quoteFor(incoming(target, source.groupId, "Post", 101, quote = quoteFor(first)))
    GatewayController.handle(context, incoming(local, source.groupId, "!blocklist add", 102, quote = quoted))
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add admin", 103, quote = quoted))
    GatewayController.handle(context, incoming(admin, null, "!blocklist add", 104, quote = quoted))
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add", 105, quote = quoted))
    verify(exactly = 1) { BlocklistGroupActions.apply(context, report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) }
    assertEquals(admin, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("Added as a member"))
  }

  @Test fun `a verified quote allows blocklist add after removal but a mention or missing original does not`() {
    val admin = recipients.createRecipient("Reporting admin")
    val former = recipients.createRecipient("Unknown")
    val source = recipients.createGroup(admin, former)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    val quote = quoteFor(incoming(former, source.groupId, "Before leaving", 100))
    val elsewhere = quoteFor(incoming(former, recipients.createGroup(admin).groupId, "Other group", 101))
    val state = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(former).requireAci().toByteString()
    SignalDatabase.groups.update(source.groupId, state.copy(members = state.members.filterNot { it.aciBytes == aci }), null)
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) } answers {
      val guard = arg<Runnable>(5)
      guard.run()
      guard.run()
      assertEquals(former, arg<Recipient>(2).id)
      val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
      val member = DecryptedMember(aciBytes = aci, role = Member.Role.DEFAULT)
      SignalDatabase.groups.update(report.groupId, current.copy(members = current.members + member), null)
    }
    GatewayController.handle(context, blocklistInput(admin, source.groupId, former, timestamp = 102))
    GatewayController.handle(context, blocklistInput(admin, source.groupId, former, admin = true, timestamp = 103))
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add", 104, quote = elsewhere))
    val missing = QuoteModel(1234, former, "Missing", QuoteMissingState.Original, null, null, QuoteModel.Type.NORMAL, null)
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add", 105, quote = missing))
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add", 106, quote = quote))
    verify(exactly = 1) { BlocklistGroupActions.apply(context, report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) }
    assertTrue(sent.last().body.contains("Added as a member"))
    assertTrue(sent.all { it.threadRecipient.id == admin })
  }

  @Test fun `blocklist commands ignore DMs missing groups unrelated admins fake mentions and disabled XML`() {
    val admin = recipients.createRecipient("Local admin")
    val target = recipients.createRecipient("Target")
    val source = recipients.createGroup(admin, target)
    val report = recipients.createGroup(admin)
    mockkObject(BlocklistGroupActions)
    justRun { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target))
    every { GroupTable.blocklistReportGroup() } returns GroupId.v2orThrow(ByteArray(32) { 4 }).toString()
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 101))
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    GatewayController.handle(context, blocklistInput(admin, null, target, timestamp = 102))
    assertTrue(sent.isEmpty())
    GatewayController.handle(context, incoming(admin, source.groupId, "!blocklist add admin @Target", 103))
    assertTrue(sent.single().body.contains("Signal mention"))
    val active = xml
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!blocklist", false)
    xml = document.toXml()
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target, admin = true, timestamp = 104))
    xml = active
    demote(report, admin)
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 105))
    assertEquals(1, sent.size)
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
  }

  @Test fun `blocklist command checks the reporting admin again under the membership lock`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Target")
    val source = recipients.createGroup(admin, target)
    val report = recipients.createGroup(admin)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    var changed = false
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), any(), true, any()) } answers {
      val guard = arg<Runnable>(5)
      guard.run()
      demote(report, admin)
      guard.run()
      changed = true
    }
    GatewayController.handle(context, blocklistInput(admin, source.groupId, target, admin = true))
    verify(exactly = 1) { BlocklistGroupActions.apply(any(), report.groupId, any(), any(), true, any()) }
    assertFalse(changed)
    assertTrue(sent.isEmpty())
  }

  @Test fun `blocklist admin command promotes members and approves requests without an ordinary add`() {
    val admin = recipients.createRecipient("Admin")
    val member = recipients.createRecipient("Member")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin, applicant)
    val report = recipients.createGroup(admin, member)
    demote(report, member)
    val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
    val request = DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 42)
    SignalDatabase.groups.update(report.groupId, current.copy(requestingMembers = listOf(request)), null)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) } answers { arg<Runnable>(5).run() }
    GatewayController.handle(context, blocklistInput(admin, report.groupId, member, admin = true))
    GatewayController.handle(context, blocklistInput(admin, source.groupId, applicant, admin = true, timestamp = 101))
    verify(exactly = 1) { BlocklistGroupActions.apply(any(), report.groupId, match { it.id == member }, BlocklistGroupActions.Action.PROMOTE, true, any()) }
    verify(exactly = 1) { BlocklistGroupActions.apply(any(), report.groupId, match { it.id == applicant }, BlocklistGroupActions.Action.APPROVE, true, any()) }
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), BlocklistGroupActions.Action.ADD, any(), any()) }
  }

  @Test fun `blocklist help is restricted to current reporting admins even outside the reporting group`() {
    val admin = recipients.createRecipient("Reporting admin")
    val other = recipients.createRecipient("Source admin")
    val source = recipients.createGroup(admin, other)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { GroupTable.blocklistReportGroup() } returns report.groupId.toString()
    GatewayController.handle(context, incoming(other, source.groupId, "!help"))
    runHelpEdits()
    val edit = sent.single { "!blocklist add admin @user" in it.body }
    assertTrue("!blocklist add @user" in edit.body)
    assertFalse("!blocklist cleanup" in edit.body)
    val cleanup = sent.single { "!blocklist cleanup" in it.body }
    val cleanupId = SignalDatabase.messages.getMessageFor(cleanup.sentTimeMillis, Recipient.self().id)!!.id
    assertEquals(setOf(other), GatewayAudience.targets(context, GatewayAudience.metadata(context, cleanupId), cleanup.threadRecipient))
    val id = SignalDatabase.messages.getMessageFor(edit.sentTimeMillis, Recipient.self().id)!!.id
    val audience = GatewayAudience.metadata(context, id)
    assertEquals(setOf(admin), GatewayAudience.targets(context, audience, edit.threadRecipient))
    demote(report, admin)
    assertTrue(GatewayAudience.targets(context, audience, edit.threadRecipient).isEmpty())
  }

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
    assertTrue(GatewayController.handle(context, contactInput(sender, target, 100)))
    assertEquals("This contact is not on the ACI-Blocklist.", sent.single().body)
    assertTrue(Recipient.resolved(sender).fresh().isProfileSharing)

    cachedBlocklist = null
    every { GroupTable.getBlocklist(false) } returns emptySet()
    assertTrue(GatewayController.handle(context, contactInput(sender, target, 101)))
    assertTrue(sent.last().body.contains("unavailable"))
    cachedBlocklist = setOf(target.toString())
    assertTrue(GatewayController.handle(context, contactInput(sender, target, 102)))
    assertEquals("This contact is on the ACI-Blocklist.", sent.last().body)
    assertEquals(3, sent.size)
    verify(exactly = 0) { GroupTable.getBlocklist(true) }
  }

  @Test fun `contact check never guesses from names or phone numbers or accepts multiple targets`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    onlineBlocklist = setOf(recipients.selfAci.toString())
    val card = Contact(null, recipients.selfAci.toString(), listOf(Contact.Phone(recipients.selfE164, Contact.Phone.Type.MOBILE, null)), emptyList(), emptyList(), null)
    GatewayController.handle(context, incoming(sender, body = "", contacts = listOf(card)))
    GatewayController.handle(context, contactInput(sender, ACI.UNKNOWN, 101))
    assertEquals(2, sent.size)
    assertTrue(sent.all { it.body.contains("valid Signal account ID") })
    GatewayController.handle(context, incoming(sender, body = "", timestamp = 102, contacts = listOf(card, card)))
    assertEquals("Please share one contact at a time.", sent.last().body)
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
  }

  @Test fun `contact check cooldown silences repeat cards per caller independently of DM scans and releases failed sends`() {
    xml = xml.replace("<contactminutes>0", "<contactminutes>5")
    val first = recipients.createRecipient("First", profileSharing = false)
    val second = recipients.createRecipient("Second", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val input = contactInput(first, target, 100)
    GatewayController.handle(context, input)
    val pending = sent.single()
    assertTrue(pending.body.contains("another contact in 5 min"))
    GatewayController.handle(context, contactInput(first, ACI.from(UUID.randomUUID()), 101))
    assertEquals(1, sent.size)
    GatewayRuntime.failed(context, SignalDatabase.messages.getMessageFor(pending.sentTimeMillis, recipients.self)!!.id)
    val retry = contactInput(first, target, 102)
    GatewayController.handle(context, retry)
    assertEquals(2, sent.size)
    GatewayRuntime.sent(context, first.toLong(), sent.last().sentTimeMillis)
    assertTrue(store.invocationSent(retry))
    GatewayController.handle(context, retry)
    GatewayController.handle(context, contactInput(first, target, 103))
    GatewayController.handle(context, contactInput(second, target, 104))
    assertEquals(listOf(first, first, second), sent.map { it.threadRecipient.id })
    verify(exactly = 3) { GroupTable.getBlocklist(false) }
    GatewayController.handle(context, incoming(first, body = "!scan", timestamp = 105))
    assertEquals(1, jobs.filterIsInstance<GatewayDmScanRefreshJob>().size)
    store.clearExpired(System.currentTimeMillis() + 300_000)
    GatewayController.handle(context, contactInput(first, target, 106))
    assertEquals(5, sent.size)
  }

  @Test fun `contact check skips groups blocked and hidden senders paused automation and secondary devices`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val group = recipients.createGroup(sender)
    GatewayController.handle(context, contactInput(sender, target, 100, group.groupId))
    val dm = contactInput(sender, target, 101)
    every { recipients.signalStore.account.isPrimaryDevice } returns false
    GatewayController.handle(context, dm)
    every { recipients.signalStore.account.isPrimaryDevice } returns true
    xml = xml.replace("<paused>0", "<paused>1")
    GatewayController.handle(context, dm)
    xml = xml.replace("<paused>1", "<paused>0")
    SignalDatabase.recipients.markHidden(sender)
    GatewayController.handle(context, dm)
    val blocked = recipients.createRecipient("Blocked")
    val blockedDm = contactInput(blocked, target, 102)
    SignalDatabase.recipients.setBlocked(blocked, true, System.currentTimeMillis())
    GatewayController.handle(context, blockedDm)
    assertTrue(sent.isEmpty())
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
  }

  @Test fun `contact check rechecks for deletion or blocking during the blocklist fetch`() {
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    val input = contactInput(sender, target, 100)
    every { GroupTable.getBlocklist(false) } answers {
      SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(input), sender)
      emptySet()
    }
    GatewayController.handle(context, input)
    every { GroupTable.getBlocklist(false) } answers {
      SignalDatabase.recipients.setBlocked(sender, true, System.currentTimeMillis())
      emptySet()
    }
    GatewayController.handle(context, contactInput(sender, target, 101))
    assertTrue(sent.isEmpty())
  }

  @Test fun `contact check paused during lookup releases the reservation without posting a result`() {
    xml = xml.replace("<contactminutes>0", "<contactminutes>5")
    val sender = recipients.createRecipient("Sender", profileSharing = false)
    val target = ACI.from(UUID.randomUUID())
    every { GroupTable.getBlocklist(false) } answers {
      xml = xml.replace("<paused>0", "<paused>1")
      emptySet()
    }
    val job = GatewayCommandJob(contactInput(sender, target, 100)).apply { setContext(context) }
    assertTrue(job.run().isSuccess)
    assertTrue(sent.isEmpty())

    xml = xml.replace("<paused>1", "<paused>0")
    every { GroupTable.getBlocklist(false) } returns emptySet()
    GatewayController.handle(context, contactInput(sender, target, 101))
    assertEquals(sender, sent.single().threadRecipient.id)
  }

  @Test fun `noncontact DM scan is cached first then refreshes all groups exactly once`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    val target = recipients.createRecipient("Applicant")
    val first = recipients.createGroup(admin, target)
    val second = recipients.createGroup(admin, target)
    rename(first, "Alpha"); rename(second, "Beta")
    val input = incoming(admin, body = "!scan")
    assertTrue(GatewayController.handle(context, input))
    assertTrue(sent.single().body.contains("Alpha"))
    assertTrue(sent.single().body.contains("Beta"))
    assertTrue(sent.single().body.contains("15 minutes"))
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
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
    verify(exactly = 1) { GroupTable.getBlocklist(forceRefresh = true) }
    assertEquals(initialId, sent.last().messageToEdit)
    assertEquals(2, sent.last().mentions.count { it.recipientId == target })
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
    GatewayController.handle(context, incoming(admin, body = "!scan", timestamp = 101))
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

    assertTrue(GatewayController.handle(context, incoming(admin, body = "!scan")))
    val original = checkReceived(sent.single())
    SignalDatabase.messages.markAsSent(original)
    val refresh = jobs.filterIsInstance<GatewayDmScanRefreshJob>().single().also { it.setContext(context) }
    assertTrue(refresh.run().isSuccess)
    assertEquals(original, sent.last().messageToEdit)
    checkReceived(sent.last())
  }

  @Test fun `groupid DM preserves existing and noncontact states without group acknowledgement`() {
    listOf(false, true).forEach { contact ->
      val admin = recipients.createRecipient("Admin", profileSharing = contact)
      val group = recipients.createGroup(admin)
      val id = incoming(admin, group.groupId, "!groupid")
      val before = sent.size
      assertTrue(GatewayController.handle(context, id))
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
      assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!gateway group $destination", 100L + index)))
      assertEquals(original, xml)
      assertEquals(admin, sent.last().threadRecipient.id)
    }
    assertEquals(4, sent.size)
  }

  @Test fun `groupid from ordinary member is silent`() {
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(member)
    demote(group, member)
    GatewayController.handle(context, incoming(member, group.groupId, "!groupid"))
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
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!gateway mentionadmins disable", 101)))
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
    GatewayController.handle(context, incoming(member, group.groupId, "!help"))
    assertFalse(sent.last().body.contains("Gateway source controls"))
    assertFalse(sent.last().body.contains("!scan"))
    assertFalse(sent.last().body.contains("!aci"))
    assertFalse(sent.last().body.contains("!cleanup"))
    GatewayController.handle(context, incoming(admin, group.groupId, "!help", 101))
    runHelpEdits()
    assertTrue(sent.last().body.contains("Gateway source controls"))
    assertTrue(sent.last().body.contains("!scan"))
    assertTrue(sent.last().body.contains("!aci @user"))
    assertTrue(sent.last().body.contains("!cleanup @user"))
    update(group.groupId.toString(), "throttle", "1")
    GatewayController.handle(context, incoming(admin, group.groupId, "!help", 102))
    runHelpEdits()
    assertFalse(sent.last().body.contains("Gateway source controls"))
    assertTrue(sent.last().body.contains("!scan"))
  }

  @Test fun `malformed throttled Gateway configuration command stays silent`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    GatewayController.handle(context, incoming(admin, group.groupId, "!gateway unknown"))
    assertTrue(sent.isEmpty())
  }

  @Test fun `queued prompt is cancelled on throttle and can be issued again on resume`() {
    val group = recipients.createGroup()
    configureSource(group)
    val sourceId = group.groupId.toString()
    update(sourceId, "admin", "1"); update(sourceId, "groupid", sourceId); update(sourceId, "enabled", "1")
    val source = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(sourceId)
    val request = store.intake(source, recipients.selfAci.toString(), 1, GatewayDefaults(), 100)
    store.save(request, request.transition(GatewayPhase.PROMPTING) { it.put("promptId", 99) })
    store.reserveOutgoing("review:${request.id}:prompt:0", request.id, "spam", 1000)
    update(sourceId, "throttle", "1")
    assertFalse(GatewayRuntime.maySend(context, 1000))
    assertEquals(GatewayPhase.WAITING_FOR_MEMBERSHIP, store.request(request.id)!!.phase)
    assertNull(store.outgoing("review:${request.id}:prompt:0"))
  }

  @Test fun `emergency pause suppresses tracked automation but preserves reporting transport and recovery`() {
    xml = xml.replace("<paused>0</paused>", "<paused>1</paused>")
    store.reserveOutgoing("ordinary:0", 0, "command", 1000)
    store.reserveOutgoing("recovery:0", 0, "owner-recovery", 2000)
    assertFalse(GatewayRuntime.maySend(context, 1000))
    assertTrue(GatewayRuntime.maySend(context, 2000))
    // Existing reporting announcements use their own transport and have no Assistant outbox marker.
    assertTrue(GatewayRuntime.maySend(context, 3000))
  }

  @Test fun `delayed reminders cannot hold the immediate request queue`() {
    val timer = GatewayWorkJob(17, 86400000)
    val immediate = GatewayWorkJob(17)
    assertNotEquals(timer.parameters.queue, immediate.parameters.queue)
    val restored = GatewayWorkJob.Factory().create(timer.parameters, timer.serialize())
    restored.setContext(context)
    assertTrue(restored.run().isSuccess)
    assertEquals(immediate.parameters.queue, jobs.filterIsInstance<GatewayWorkJob>().single().parameters.queue)
  }

  @Test fun `Gateway media deletion rechecks room policy and emergency pause without changing normal deletes`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    configureSource(room)
    val id = room.groupId.toString()
    update(id, "admin", "1"); update(id, "groupid", id); update(id, "enabled", "1"); update(id, "deletemedia", "1")
    val source = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(id)
    store.intake(source, Recipient.resolved(applicant).requireAci().toString(), 1, GatewayDefaults(), System.currentTimeMillis())
    val message = incoming(applicant, room.groupId, "media caption", System.currentTimeMillis())
    store.trackMediaDelete(message)
    assertTrue(GatewayRuntime.mayDelete(context, message))
    update(id, "deletemedia", "0")
    assertFalse(GatewayRuntime.mayDelete(context, message))
    store.forgetMediaDelete(message)
    xml = xml.replace("<paused>0</paused>", "<paused>1</paused>")
    assertTrue(GatewayRuntime.mayDelete(context, message))
  }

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

  @Test fun `internal Gateway ban automatically starts screening without a shared human admin`() {
    val sourceAdmin = recipients.createRecipient("Source admin")
    val roomAdmin = recipients.createRecipient("Gateway admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(sourceAdmin)
    val room = recipients.createGroup(roomAdmin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    val sourceId = source.groupId.toString()
    update(sourceId, "enabled", "1")
    update(sourceId, "admin", "1")
    val aci = Recipient.resolved(applicant).requireAci()
    val originalSource = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(source.groupId, originalSource.copy(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString(), timestamp = 1))), null)
    val originalRoom = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(room.groupId, originalRoom.copy(bannedMembers = listOf(DecryptedBannedMember(serviceIdBytes = aci.toByteString(), timestamp = 1))), null)
    mockkStatic(GatewayGroupActions::class)
    every { GatewayGroupActions.apply(any(), room.groupId, any(), "ADD", any()) } answers {
      arg<Runnable>(4).run()
      val current = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
      val member = current.members.first().copy(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)
      SignalDatabase.groups.update(room.groupId, current.copy(members = current.members + member, bannedMembers = emptyList()), null)
      null
    }
    val engine = GatewayEngine(store, SignalGatewayPlatform(context, store))
    engine.intake(sourceId)
    val request = store.requests().single()
    repeat(3) { engine.step(request.id) }
    assertEquals(GatewayPhase.PROMPTING, store.request(request.id)!!.phase)
    verify(exactly = 1) { GatewayGroupActions.apply(any(), room.groupId, any(), "ADD", any()) }
    assertEquals(1, sent.size)
    assertEquals(room.recipientId, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains(GatewayConfiguration.parse(CommandDocument.parse(xml)).defaults.spamText))
    assertFalse(sent.single().body.contains("!gateway admit"))
    assertTrue(SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup.bannedMembers.isEmpty())
    assertEquals(1L, SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup.requestingMembers.single().timestamp)
  }

  @Test fun `legacy admission command resumes an old ban-blocked review before separate source approval`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    val sourceId = source.groupId.toString()
    update(sourceId, "enabled", "1")
    update(sourceId, "admin", "1")
    val aci = Recipient.resolved(applicant).requireAci()
    val sourceState = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(source.groupId, sourceState.copy(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString(), timestamp = 1))), null)
    val roomState = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(room.groupId, roomState.copy(bannedMembers = listOf(DecryptedBannedMember(serviceIdBytes = aci.toByteString(), timestamp = 1))), null)
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    val request = store.intake(config.groups.getValue(sourceId), aci.toString(), 1, config.defaults, System.currentTimeMillis())
    val engine = GatewayEngine(store, SignalGatewayPlatform(context, store))
    store.finish(request, "gateway_banned; source request unchanged")

    mockkStatic(GatewayGroupActions::class)
    every { GatewayGroupActions.apply(any(), any(), any(), any(), any()) } answers {
      arg<Runnable>(4).run()
      val groupId = arg<GroupId.V2>(1)
      val current = SignalDatabase.groups.requireGroup(groupId).requireV2GroupProperties().decryptedGroup
      val member = current.members.first().copy(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)
      SignalDatabase.groups.update(groupId, current.copy(members = current.members + member,
        bannedMembers = current.bannedMembers.filterNot { it.serviceIdBytes == aci.toByteString() },
        requestingMembers = current.requestingMembers.filterNot { it.aciBytes == aci.toByteString() }), null)
      null
    }
    assertFalse(SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup.members.any { it.aciBytes == aci.toByteString() })
    val command = incoming(admin, room.groupId, "!gateway admit ${request.id}")
    assertTrue(SignalDatabase.mentions.getMentionsForMessage(command).isEmpty())
    assertTrue(GatewayController.handle(context, command))
    assertTrue(GatewayController.handle(context, command)) // Job replay cannot reset or duplicate admission.
    assertEquals(GatewayPhase.INTAKE, store.request(request.id)!!.phase)
    engine.step(request.id)
    assertEquals(GatewayPhase.PROMPTING, store.request(request.id)!!.phase)
    verify(exactly = 1) { GatewayGroupActions.apply(any(), room.groupId, any(), "ADD", any()) }
    assertTrue(SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup.bannedMembers.isEmpty())
    assertEquals(1, SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup.requestingMembers.size)

    val prompt = sent.last()
    assertTrue(prompt.body.contains(config.defaults.spamText))
    val promptId = SignalDatabase.messages.getMessageFor(prompt.sentTimeMillis, Recipient.self().id)!!.id
    SignalDatabase.messages.markAsSent(promptId)
    engine.step(request.id)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    val answer = incoming(applicant, room.groupId, "I would like to join")
    engine.answer(room.groupId.toString(), aci.toString(), answer, System.currentTimeMillis(), "I would like to join this group.")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
    engine.decide(room.groupId.toString(), aci.toString(), store.request(request.id)!!.number, Recipient.resolved(admin).requireAci().toString(), true)
    engine.step(request.id)
    engine.step(request.id)
    assertEquals("approved", store.request(request.id)!!.data.getString("reason"))
    assertTrue(sent.last().body.contains("Result: Approved"))
    assertTrue(store.request(request.id)!!.data.getLong("auditId") > 0)
  }

  @Test fun `automatic admission revalidates bot admin source generation and blocklist after conflict retries`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin)
    val row = waitingForResponse(source, room, applicant, System.currentTimeMillis())
    store.save(row, row.transition(GatewayPhase.ADMITTING))
    val request = store.request(row.id)!!
    val aci = Recipient.resolved(applicant).requireAci()
    val originalSource = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
      .copy(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString(), timestamp = 1)))
    val originalRoom = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
      .copy(bannedMembers = listOf(DecryptedBannedMember(serviceIdBytes = aci.toByteString(), timestamp = 1)))
    mockkStatic(GatewayGroupActions::class)

    listOf("role", "generation", "blocklist").forEach { change ->
      cachedBlocklist = emptySet()
      SignalDatabase.groups.update(source.groupId, originalSource, null)
      SignalDatabase.groups.update(room.groupId, originalRoom, null)
      var checks = 0
      every { GatewayGroupActions.apply(any(), any(), any(), any(), any()) } answers {
        val guard = arg<Runnable>(4)
        guard.run()
        checks++
        when (change) {
          "role" -> demote(room, Recipient.self().id)
          "generation" -> SignalDatabase.groups.update(source.groupId, originalSource.copy(requestingMembers = emptyList()), null)
          "blocklist" -> cachedBlocklist = setOf(aci.toString())
        }
        guard.run()
        checks++
        null
      }
      assertThrows(if (change == "role") IllegalArgumentException::class.java else java.io.IOException::class.java) {
        SignalGatewayPlatform(context, store).mutate(request, GatewayMutation.ADD)
      }
      assertEquals(1, checks)
      val currentRoom = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
      assertEquals(originalRoom.bannedMembers, currentRoom.bannedMembers)
      assertFalse(currentRoom.members.any { it.aciBytes == aci.toByteString() })
    }
  }

  @Test fun `human admin loss during a native conflict retry prevents approval`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val group = recipients.createGroup(admin)
    configureSource(group)
    val id = group.groupId.toString()
    update(id, "admin", "1"); update(id, "groupid", id); update(id, "enabled", "1")
    val original = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, original.copy(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1))), null)
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    val request = store.intake(config.groups.getValue(id), Recipient.resolved(applicant).requireAci().toString(), 1, config.defaults, 100)
    store.save(request, request.transition(GatewayPhase.APPROVING))
    mockkStatic(GatewayGroupActions::class)
    var checks = 0
    every { GatewayGroupActions.apply(any(), any(), any(), any(), any()) } answers {
      val guard = arg<Runnable>(4)
      guard.run(); checks++
      demote(group, admin)
      guard.run(); checks++
      null
    }
    assertThrows(IllegalArgumentException::class.java) {
      SignalGatewayPlatform(context, store).mutate(store.request(request.id)!!, GatewayMutation.APPROVE, Recipient.resolved(admin).requireAci().toString())
    }
    assertEquals(1, checks)
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup.requestingMembers.isNotEmpty())
  }

  @Test fun `default group scan cooldown stays zero and Gateway throttle does not disable scans`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    repeat(2) {
      // False hands the command to the unchanged ordinary group scan path.
      assertFalse(GatewayController.handle(context, incoming(admin, group.groupId, "!scan", 100L + it)))
    }
    assertTrue(sent.isEmpty())
  }

  @Test fun `a membership refresh retry does not download the DM blocklist a second time`() {
    val admin = recipients.createRecipient("Admin", profileSharing = false)
    recipients.createGroup(admin)
    GatewayController.handle(context, incoming(admin, body = "!scan"))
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
    verify(exactly = 1) { GroupTable.getBlocklist(forceRefresh = true) }
  }

  @Test fun `a colliding timestamp cannot classify another Signal message as Assistant automation`() {
    xml = xml.replace("<paused>0</paused>", "<paused>1</paused>")
    store.reserveOutgoing("command:0", 0, "command", 1000)
    store.bindRecipient(1000, 7)
    store.outgoingInserted("command:0", 99)
    assertTrue(GatewayRuntime.maySend(context, 1000, 8, 100))
    assertTrue(GatewayRuntime.maySend(context, 1000, 7, 100))
    assertFalse(GatewayRuntime.maySend(context, 1000, 7, 99))
  }

  @Test fun `tracking failure after successful transport cannot fail the native Signal send`() {
    every { GatewayDatabase.get(any()) } throws IllegalStateException("Simulated unavailable tracking store")
    GatewayRuntime.sent(context, 7, 1000)
    // Profile sharing fails closed while ordinary untracked Signal transport can continue.
    assertTrue(GatewayRuntime.preservesContact(context, 7, 1000))
    assertTrue(GatewayRuntime.maySend(context, 1000, 7, 99))
  }

  @Test fun `cancelling an Assistant send releases only its own pending timestamp`() {
    val target = Recipient.resolved(recipients.createRecipient("Applicant"))
    val timestamp = System.currentTimeMillis()
    GatewayRuntime.prepareSend(context, target, timestamp, 0, false)
    GatewayRuntime.prepareSend(context, target, timestamp + 1, 0, false)
    xml = xml.replace("<paused>0</paused>", "<paused>1</paused>")
    assertFalse(GatewayRuntime.maySend(context, timestamp, target.id.toLong()))
    assertNull(store.outgoingRequest(timestamp))

    every { GatewayDatabase.get(any()) } throws IllegalStateException("Simulated unavailable tracking store")
    assertTrue(GatewayRuntime.maySend(context, timestamp, target.id.toLong()))
    assertFalse(GatewayRuntime.maySend(context, timestamp + 1, target.id.toLong()))
    every { GatewayDatabase.get(any()) } returns store
    assertFalse(GatewayRuntime.maySend(context, timestamp + 1, target.id.toLong()))
  }

  @Test fun `an early native acknowledgement retains contact protection until the Signal send commit`() {
    val applicant = recipients.createRecipient("Applicant", profileSharing = false)
    val target = Recipient.resolved(applicant)
    val platform = SignalGatewayPlatform(context, store)
    val reply = platform.template("dm_status", mapOf("operation_status" to GatewayText("Status")))
    val id = platform.sendOnce("private-status:17", 0, "dm_status", target, reply).single()
    val timestamp = sent.single().sentTimeMillis
    GatewayRuntime.acknowledged(context, applicant.toLong(), timestamp, id)
    assertTrue(GatewayRuntime.preservesContact(context, applicant.toLong(), timestamp))
    assertNull(platform.sendState(id).sentAt)
    SignalDatabase.messages.markAsSent(id)
    GatewayRuntime.sent(context, applicant.toLong(), timestamp, id)
    assertFalse(GatewayRuntime.preservesContact(context, applicant.toLong(), timestamp))
    assertFalse(Recipient.resolved(applicant).fresh().isProfileSharing)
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

    assertTrue(GatewayController.handle(context, input))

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
    GatewayController.handle(context, incoming(admin, room.groupId, "!deny", now, quote = answer))
    assertTrue(sent.single().body.contains("displayed number"))
    GatewayController.handle(context, incoming(other, room.groupId, "!approve 1", now + 1, quote = answer))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(first.id)!!.phase)
    GatewayController.handle(context, incoming(admin, room.groupId, "!approve 2", now + 2, quote = answer))
    GatewayController.handle(context, incoming(admin, room.groupId, "!deny", now + 3, quote = otherAnswer))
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
    GatewayController.handle(context, incoming(reviewer, source.groupId, "!gateway mode 2"))
    assertTrue(sent.isEmpty())
    GatewayController.handle(context, incoming(reviewer, room.groupId, "!gateway mode 2", 101))
    assertEquals(original, xml)
    assertEquals(reviewer, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("in the source group"))
    GatewayController.handle(context, incoming(admin, source.groupId, "!gateway mode 2", 102))
    assertEquals(admin, sent.last().threadRecipient.id)
    assertTrue(sent.last().body.contains("1 (Only source admins can approve or deny) → 2"))
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    assertEquals(GatewayMode.INCLUDE_ROOM_ADMINS, config.groups.getValue(id).mode)
    assertEquals(GatewayMode.SOURCE_ADMINS, config.groups.getValue(room.groupId.toString()).mode)
    assertTrue(privateGatewayStatus(reviewer, room.groupId, 103).contains("Mode 2 (1 linked source)"))
    GatewayController.handle(context, incoming(admin, source.groupId, "!gateway mode 1", 104))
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
      GatewayController.handle(context, incoming(reviewer, room.groupId, "$command \uFFFC 1", 100L + index, mentions = listOf(Mention(applicant, command.length + 1, 1))))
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

    GatewayController.handle(context, input)

    assertEquals(GatewayPhase.INTAKE, store.request(fresh.id)!!.phase)
    assertTrue(sent.single().body.contains("predates the current review"))
    val current = incoming(admin, room.groupId, "!approve \uFFFC 1", started + 3000, receivedTime = started + 3000, mentions = listOf(Mention(applicant, 9, 1)))
    GatewayController.handle(context, current)
    assertEquals(GatewayPhase.APPROVING, store.request(fresh.id)!!.phase)
  }

  @Test fun `room admins see media controls before activation and can enable and disable them privately`() {
    val admin = recipients.createRecipient("Room admin", profileSharing = false)
    val source = recipients.createGroup()
    val room = recipients.createGroup(admin)
    configureSource(source)
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_GATEWAY_ID_HEX", room.groupId.toString())
    acceptConfigurationWrites()
    GatewayController.handle(context, incoming(admin, room.groupId, "!help"))
    runHelpEdits()
    assertTrue(sent.last().body.contains("!gateway deletemedia"))
    val status = privateGatewayStatus(admin, room.groupId, 101)
    assertTrue(status.contains("Media deletion in Gateway review room: disabled"))
    assertTrue(status.contains("!gateway deletemedia"))

    listOf("enable", "disable").forEachIndexed { index, toggle ->
      GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia $toggle", 102L + index * 2))
      val updated = GatewayConfiguration.parse(CommandDocument.parse(xml))
      assertEquals(toggle == "enable", updated.groups.getValue(room.groupId.toString()).deleteMedia)
      assertFalse(updated.groups.getValue(source.groupId.toString()).deleteMedia)
      assertEquals(admin, sent.last().threadRecipient.id)
      assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
      val updatedStatus = privateGatewayStatus(admin, room.groupId, 103L + index * 2)
      assertTrue(updatedStatus.contains("Media deletion in Gateway review room: ${if (toggle == "enable") "enabled" else "disabled"}"))
    }
    update(room.groupId.toString(), "throttle", "1")
    GatewayController.handle(context, incoming(admin, room.groupId, "!help", 106))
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
    GatewayController.handle(context, incoming(sourceAdmin, room.groupId, "!gateway deletemedia enable"))
    verify(exactly = 0) { GitHubAutoReply.updateConfiguration(any(), any()) }
    assertTrue(sent.isEmpty())
    GatewayController.handle(context, incoming(sourceAdmin, source.groupId, "!gateway deletemedia enable", 101))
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

    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))

    val updated = CommandDocument.parse(xml)
    val policy = GatewayConfiguration.parse(updated).groups.getValue(room.groupId.toString())
    assertTrue(policy.deleteMedia)
    assertFalse(policy.publiclyListed)
    val privateGroups = updated.document.documentElement.direct("gateway")!!.direct("privategroups")!!
    assertEquals(room.groupId.toString(), privateGroups.direct("group")!!.direct("groupid")!!.textContent)
    assertEquals("1", privateGroups.direct("group")!!.direct("silent")!!.textContent)
    assertFalse(updated.render("!groups") { org.thoughtcrime.securesms.github.CommandLinkState() }!!.text.contains("Unlisted lobby"))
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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))
    assertFalse(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).deleteMedia)
    assertFalse(sent.last().body.contains("configuration updated"))
  }

  @Test fun `media control enabled by command queues deletion only for active applicant attachments`() {
    val admin = recipients.createRecipient("Room admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    acceptConfigurationWrites()
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia enable"))
    val media = incoming(applicant, room.groupId, "caption", System.currentTimeMillis(), attachments = listOf(image()))
    observe(media)
    assertEquals(1, jobs.filterIsInstance<AdminDeleteSendJob>().size)
    assertTrue(store.mediaDeleteTracked(media))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia disable", 101))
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

  @Test fun `startup and previously queued intake leave Gateway idle until registration and account identity are ready`() {
    val source = configureMissingSource()
    every { recipients.signalStore.account.isRegistered } returns false

    // Run directly to cover jobs persisted by versions without a registration constraint.
    assertTrue(GatewayWorkJob(0).also { it.setContext(context) }.run().isSuccess)
    every { recipients.signalStore.account.aci } returns null
    assertTrue(GatewayWorkJob.intake(source).also { it.setContext(context) }.run().isSuccess)
    every { recipients.signalStore.account.isRegistered } returns true
    assertTrue(GatewayWorkJob(0).also { it.setContext(context) }.run().isSuccess)
    assertTrue(GatewayRequestPollJob().also { it.setContext(context) }.run().isSuccess)
    verify(exactly = 0) { GitHubAutoReply.configurationSnapshot(any(), any()) }
    verify(exactly = 0) { GatewayDatabase.get(any()) }
    assertTrue(jobs.isEmpty())
  }

  @Test fun `startup and polling skip a missing source until Signal restores it`() {
    val key = GroupMasterKey(ByteArray(GroupMasterKey.SIZE))
    val source = configureMissingSource(key)
    assertTrue(GatewayWorkJob(0).also { it.setContext(context) }.run().isSuccess)
    val intake = jobs.filterIsInstance<GatewayWorkJob>().single()
    val poll = jobs.filterIsInstance<GatewayRequestPollJob>().single()
    val other = recipients.createGroup()
    jobs.clear()
    assertTrue(intake.also { it.setContext(context) }.run().isSuccess)
    assertTrue(poll.also { it.setContext(context) }.run().isRetry)
    verify(exactly = 0) { GroupManager.updateGroupFromServer(any(), key, GroupsV2StateProcessor.LATEST, any()) }
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), other.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    assertTrue(store.requests().isEmpty())
    assertTrue("Unexpected jobs during recovery: ${jobs.map { it.factoryKey }}", jobs.isEmpty())

    val applicant = recipients.createRecipient("Applicant")
    val state = SignalDatabase.groups.requireGroup(other.groupId).requireV2GroupProperties().decryptedGroup
    val pending = DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 55)
    assertEquals(source, SignalDatabase.groups.create(key, state.copy(requestingMembers = listOf(pending)), null).toString())
    assertTrue(poll.run().isRetry)
    assertEquals(source, store.requests().single().source)
    assertEquals(55L, store.requests().single().generation)
  }

  @Test fun `startup recovery leaves an existing review alone when the room loses its V2 data during refresh`() {
    val source = recipients.createGroup()
    val room = recipients.createGroup()
    val applicant = recipients.createRecipient("Applicant")
    val request = waitingForResponse(source, room, applicant, 1)
    every { GroupManager.forceSanityUpdateFromServer(any(), room.masterKey, any()) } answers {
      recipients.signalDatabase.writeableDatabase.execSQL(
        "UPDATE ${GroupTable.TABLE_NAME} SET ${GroupTable.V2_DECRYPTED_GROUP} = NULL WHERE ${GroupTable.GROUP_ID} = ?",
        arrayOf(room.groupId.toString())
      )
    }

    val job = GatewayWorkJob(request.id).also { it.setContext(context) }
    assertTrue(job.run().isSuccess)
    assertTrue(job.run().isSuccess)
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), room.masterKey, any()) }
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    assertTrue(sent.isEmpty())
  }

  @Test fun `request polling covers sources and other bot-admin groups without forced XML or blocklist checks`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    jobs.clear()
    val job = GatewayRequestPollJob().also { it.setContext(context) }
    val result = job.run()
    assertTrue(result.isRetry)
    assertEquals(30000L, pollBackoff(result))
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), room.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.configurationSnapshot(any(), true) }
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
    assertTrue("Unexpected jobs during polling: ${jobs.map { it.factoryKey }}", jobs.isEmpty())
    assertNotEquals(GatewayWorkJob(1).parameters.queue, job.parameters.queue)
  }

  @Test fun `request polling discovers a server join without a received group event`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    configureSource(source)
    update(source.groupId.toString(), "groupid", room.groupId.toString())
    update(source.groupId.toString(), "enabled", "1")
    val current = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    every { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) } answers {
      SignalDatabase.groups.update(source.groupId, current.copy(requestingMembers = listOf(
        DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1)
      )), null)
    }
    val poll = GatewayRequestPollJob().also { it.setContext(context) }
    assertTrue(poll.run().isRetry)
    assertEquals(1L, store.requests().single().number)
    assertEquals(Recipient.resolved(applicant).requireAci().toString(), store.requests().single().aci)

    // An empty server page must still wake an intake whose previous worker never ran.
    justRun { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    jobs.clear()
    assertTrue(poll.run().isRetry)
    assertEquals(1L, store.requests().single().number)
    assertEquals(1, jobs.filterIsInstance<GatewayWorkJob>().size)
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
  }

  @Test fun `polling skips a source that loses its local group data during refresh`() {
    val source = recipients.createGroup()
    val id = source.groupId.toString()
    every { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) } answers {
      recipients.signalDatabase.writeableDatabase.execSQL(
        "UPDATE ${GroupTable.TABLE_NAME} SET ${GroupTable.V2_DECRYPTED_GROUP} = NULL WHERE ${GroupTable.GROUP_ID} = ?",
        arrayOf(id)
      )
    }
    assertNull(SignalGatewayPlatform(context, store).pollRequests(id))
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    assertTrue(store.requests().isEmpty())
  }

  @Test fun `polling discovers pending members in a bot-admin group without Gateway configuration or chat traffic`() {
    val applicant = recipients.createRecipient("Applicant")
    val group = recipients.createGroup()
    val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    every { GroupManager.updateGroupFromServer(any(), group.masterKey, GroupsV2StateProcessor.LATEST, any()) } answers {
      SignalDatabase.groups.update(group.groupId, state.copy(requestingMembers = listOf(
        DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 123)
      )), null)
    }
    assertTrue(GatewayRequestPollJob().also { it.setContext(context) }.run().isRetry)
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), group.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    assertEquals(1, SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup.requestingMembers.size)
    assertTrue(store.requests().isEmpty())
    assertTrue(sent.isEmpty())
  }

  @Test fun `committed native join changes start Gateway intake without an applicant chat message`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup()
    configureSource(source)
    update(source.groupId.toString(), "enabled", "1"); update(source.groupId.toString(), "groupid", room.groupId.toString())
    GatewayRuntime.configurationAccepted(context)
    jobs.clear()
    val state = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(source.groupId, state.copy(requestingMembers = listOf(
      DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 55)
    )), null)
    val event = jobs.filterIsInstance<GatewayWorkJob>().first { JsonJobData.deserialize(it.serialize()).getString("group") == source.groupId.toString() }
    event.setContext(context); assertTrue(event.run().isSuccess)
    val intake = jobs.filterIsInstance<GatewayWorkJob>().first { JsonJobData.deserialize(it.serialize()).getBoolean("intake") }
    intake.setContext(context); assertTrue(intake.run().isSuccess)
    assertEquals(55L, store.requests().single().generation)
  }

  @Test fun `polling stops for emergency pause source throttle and explicit polling disable`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    val job = GatewayRequestPollJob().also { it.setContext(context) }
    xml = xml.replace("<paused>0</paused>", "<paused>1</paused>")
    assertTrue(job.run().isSuccess)
    xml = xml.replace("<paused>1</paused>", "<paused>0</paused>")
    update(source.groupId.toString(), "throttle", "1")
    assertTrue(job.run().isRetry)
    verify(exactly = 0) { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) }
    update(source.groupId.toString(), "throttle", "0")
    val document = CommandDocument.parse(xml)
    val defaults = document.document.documentElement.direct("gateway")!!.direct("defaults")!!
    (defaults.direct("joinpollseconds") ?: document.document.createElement("joinpollseconds").also(defaults::appendChild)).textContent = "0"
    xml = document.toXml()
    assertTrue(job.run().isSuccess)
    verify(exactly = 0) { GroupManager.updateGroupFromServer(any(), source.masterKey, GroupsV2StateProcessor.LATEST, any()) }
  }

  @Test fun `one unavailable source does not block other request refreshes and restored jobs use current timing`() {
    val applicant = recipients.createRecipient("Applicant")
    val first = recipients.createGroup()
    val second = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    waitingForResponse(first, room, applicant, System.currentTimeMillis() - 20000)
    waitingForResponse(second, room, applicant, System.currentTimeMillis() - 20000)
    every { GroupManager.updateGroupFromServer(any(), first.masterKey, GroupsV2StateProcessor.LATEST, any()) } throws java.io.IOException("Unavailable")
    val job = GatewayRequestPollJob()
    val restored = GatewayRequestPollJob.Factory().create(job.parameters, job.serialize()).also { it.setContext(context) }
    val result = restored.run()
    assertTrue(result.isRetry)
    assertEquals(30000L, pollBackoff(result))
    verify(exactly = 1) { GroupManager.updateGroupFromServer(any(), second.masterKey, GroupsV2StateProcessor.LATEST, any()) }
  }

  @Test fun `polling honours a current interval change and server retry after`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    val document = CommandDocument.parse(xml)
    val defaults = document.document.documentElement.direct("gateway")!!.direct("defaults")!!
    (defaults.direct("joinpollseconds") ?: document.document.createElement("joinpollseconds").also(defaults::appendChild)).textContent = "60"
    xml = document.toXml()
    val job = GatewayRequestPollJob().also { it.setContext(context) }
    assertEquals(60000L, pollBackoff(job.run()))
    every { GroupManager.updateGroupFromServer(any(), any(), GroupsV2StateProcessor.LATEST, any()) } throws NonSuccessfulResponseCodeException(429, "Rate limited", "", mapOf("Retry-After" to "120"))
    assertEquals(120000L, pollBackoff(job.run()))
  }

  @Test fun `approval command retries a busy native group promptly without losing the decision`() {
    val admin = recipients.createRecipient("Source admin")
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(admin)
    val room = recipients.createGroup(admin, applicant)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    val id = incoming(admin, room.groupId, "!approve \uFFFC 1", mentions = listOf(Mention(applicant, 9, 1)))
    every { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) } throws org.signal.core.util.groups.GroupChangeBusyException("Busy")
    val job = GatewayCommandJob(id).also { it.setContext(context) }
    val result = job.run()
    assertTrue(result.isRetry)
    assertEquals(1000L, pollBackoff(result))
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    justRun { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
    assertTrue(job.run().isSuccess)
    assertEquals(GatewayPhase.APPROVING, store.request(request.id)!!.phase)
  }

  @Test fun `unchanged room updates neither rediscover all sources nor wake waiting applicants`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    jobs.clear()
    GatewayRuntime.work(context, 0, room.groupId.toString(), emptyList(), 0)
    // Inserting the prompt can asynchronously enqueue unrelated Signal thread trimming.
    assertTrue(jobs.joinToString { "${it.factoryKey}: ${it.parameters.queue}" }, jobs.none { it is GatewayWorkJob })
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.configurationSnapshot(any(), true) }
  }

  @Test fun `waiting work uses committed pending state without forcing network refreshes`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    val state = SignalDatabase.groups.requireGroup(source.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(source.groupId, state.copy(requestingMembers = listOf(
      DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1)
    )), null)
    GatewayRuntime.work(context, request.id, "", emptyList(), 0)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(request.id)!!.phase)
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.configurationSnapshot(any(), true) }
  }

  @Test fun `external source approval still wakes and resolves the affected review`() {
    val applicant = recipients.createRecipient("Applicant")
    val source = recipients.createGroup(applicant)
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(source, room, applicant, System.currentTimeMillis() - 20000)
    jobs.clear()
    GatewayRuntime.work(context, 0, source.groupId.toString(), emptyList(), 0)
    val work = jobs.filterIsInstance<GatewayWorkJob>().first { JsonJobData.deserialize(it.serialize()).getLong("request") == request.id }
    work.setContext(context)
    assertTrue(work.run().isSuccess)
    assertEquals("externally_approved", store.request(request.id)!!.data.getString("reason"))
  }

  @Test fun `a queued reply cannot notify administrators after a committed room departure`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    val aci = Recipient.resolved(applicant).requireAci()
    store.saveSession(room.groupId.toString(), aci.toString(), store.session(room.groupId.toString(), aci.toString()).put("present", true))
    val reply = incoming(applicant, room.groupId, "My answer", System.currentTimeMillis())
    val state = SignalDatabase.groups.requireGroup(room.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(room.groupId, state.copy(members = state.members.filterNot { it.aciBytes == aci.toByteString() }), null)
    observe(reply)
    assertEquals(GatewayPhase.DENYING, store.request(request.id)!!.phase)
    assertTrue(store.request(request.id)!!.data.getBoolean("departed"))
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
    GatewayController.handle(context, incoming(admin, source.groupId, "!gateway help"))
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
    GatewayController.handle(context, incoming(admin, source.groupId, "!gateway", 101))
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
    GatewayController.handle(context, incoming(member, room.groupId, "!help"))
    runHelpEdits()
    assertFalse(sent.first().body.contains("!approve"))
    assertEquals(setOf(admin), targets(sent.single { it.body.contains("!deny") && it.body.contains("!approve") }))
    assertFalse(sent.single { it.body.contains("!gateway deletemedia") }.body.contains("!approve"))
    update(id, "mode", "2")
    sent.clear()
    GatewayController.handle(context, incoming(member, room.groupId, "!commands", 101))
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
    GatewayController.handle(context, incoming(member, group.groupId, "!help"))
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
    mockkObject(org.thoughtcrime.securesms.github.AdminCommands.Companion)
    try {
      every { org.thoughtcrime.securesms.github.AdminCommands.isAuthorized(any(), ownerAci) } returns true
      GatewayController.handle(context, incoming(member, group.groupId, "!help"))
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
    } finally { unmockkObject(org.thoughtcrime.securesms.github.AdminCommands.Companion) }
  }

  @Test fun `owner DM help includes all global controls and omits controls requiring a group`() {
    val owner = recipients.createRecipient("Owner")
    val ownerAci = Recipient.resolved(owner).requireAci().toString()
    mockkObject(org.thoughtcrime.securesms.github.AdminCommands.Companion)
    try {
      every { org.thoughtcrime.securesms.github.AdminCommands.isAuthorized(any(), ownerAci) } returns true
      GatewayController.helpAliases.forEachIndexed { index, alias ->
        GatewayController.handle(context, incoming(owner, body = alias, timestamp = 100L + index))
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
      GatewayController.handle(context, incoming(member, body = "!help"))
      assertFalse(sent.last().body.contains("!admin"))
    } finally { unmockkObject(org.thoughtcrime.securesms.github.AdminCommands.Companion) }
  }

  @Test fun `Gateway change confirmations describe the accepted setting and preserve multiline spam text`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    configureSource(group)
    acceptConfigurationWrites()
    GatewayController.handle(context, incoming(admin, group.groupId, "!gateway mentionadmins disable"))
    assertTrue(sent.last().body.contains("Administrator mentions: enabled → disabled"))
    GatewayController.handle(context, incoming(admin, group.groupId, "!gateway spamtext First line\nSecond line <&>", 101))
    assertTrue(sent.last().body.contains("Spam question: Please tell us briefly why you would like to join this group. → First line\nSecond line <&>"))
    assertEquals("First line\nSecond line <&>", GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(group.groupId.toString()).spamText)
  }

  @Test fun `a busy native group defers a restricted send instead of dropping its audience check`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val audience = GatewayAudience.scan(SignalDatabase.groups.requireGroup(group.groupId))
    every { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) } throws org.signal.core.util.groups.GroupChangeBusyException("Busy")
    val error = assertThrows(org.thoughtcrime.securesms.transport.RetryLaterException::class.java) {
      GatewayAudience.targets(context, audience.encode(), Recipient.resolved(group.recipientId))
    }
    assertEquals(1000L, error.backoff)
  }

  @Test fun `group conversion caching follows native content and never bypasses a requested refresh`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val platform = SignalGatewayPlatform(context, store)
    val id = group.groupId.toString()
    val initial = platform.group(id, false)
    assertSame(initial, platform.group(id, false))
    demote(group, admin)
    val changed = platform.group(id, false)
    assertFalse(Recipient.resolved(admin).requireAci().toString() in changed.admins)
    assertNotSame(initial, changed)
    every { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) } answers { demote(group, recipients.self) }
    assertFalse(platform.group(id, true).botAdmin)
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), group.masterKey, any()) }
  }

  @Test fun `source mutations refresh once and retry safely when the native request changes`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val group = recipients.createGroup(admin)
    configureSource(group)
    val id = group.groupId.toString()
    update(id, "groupid", id); update(id, "enabled", "1"); update(id, "admin", "1")
    val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, state.copy(requestingMembers = listOf(
      DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1)
    )), null)
    val config = GatewayConfiguration.parse(CommandDocument.parse(xml))
    val request = store.intake(config.groups.getValue(id), Recipient.resolved(applicant).requireAci().toString(), 1, config.defaults, 100)
    store.save(request, request.transition(GatewayPhase.APPROVING))
    mockkStatic(GatewayGroupActions::class)
    every { GatewayGroupActions.apply(any(), any(), any(), any(), any()) } answers { arg<Runnable>(4).run(); null }

    SignalGatewayPlatform(context, store).mutate(store.request(request.id)!!, GatewayMutation.APPROVE, Recipient.resolved(admin).requireAci().toString())

    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), group.masterKey, any()) }
    verify(exactly = 1) { GitHubAutoReply.configurationSnapshot(any(), true) }
    every { GatewayGroupActions.apply(any(), any(), any(), any(), any()) } answers {
      SignalDatabase.groups.update(group.groupId, state.copy(requestingMembers = emptyList()), null)
      arg<Runnable>(4).run()
      fail("A changed request must never reach the native mutation.")
      null
    }
    assertThrows(java.io.IOException::class.java) {
      SignalGatewayPlatform(context, store).mutate(store.request(request.id)!!, GatewayMutation.APPROVE, Recipient.resolved(admin).requireAci().toString())
    }
    GatewayEngine(store, SignalGatewayPlatform(context, store)).step(request.id)
    assertFalse(store.request(request.id)!!.active)
  }

  @Test fun `urgent work keeps room serialization and its priority across delayed retries`() {
    jobs.clear()
    val admission = GatewayWorkJob(1, 0, "room")
    val reply = GatewayWorkJob(2, true, "room")
    val departure = GatewayWorkJob("room", listOf("applicant"))
    assertEquals(admission.parameters.queue, reply.parameters.queue)
    assertEquals(reply.parameters.queue, departure.parameters.queue)
    assertTrue(queuePriority(reply) > queuePriority(admission))
    assertEquals(queuePriority(reply), queuePriority(departure))
    val delayed = GatewayWorkJob(1, 1000, "room", urgent = true)
    val restored = GatewayWorkJob.Factory().create(delayed.parameters, delayed.serialize()).also { it.setContext(context) }
    assertTrue(restored.run().isSuccess)
    assertEquals(queuePriority(reply), queuePriority(jobs.filterIsInstance<GatewayWorkJob>().single()))
  }

  @Test fun `persisted work without a priority flag remains readable after upgrade`() {
    val job = GatewayWorkJob(1)
    val legacy = JsonJobData.Builder().putLong("request", 1).putString("group", "").putStringArray("removed", emptyArray())
      .putLong("message", 0).putBoolean("timer", false).putString("room", "").putBoolean("intake", false).serialize()
    val restored = GatewayWorkJob.Factory().create(job.parameters, legacy)
    assertFalse(JsonJobData.deserialize(restored.serialize()).getBoolean("urgent"))
  }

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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway minresponsechars 20"))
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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway minresponsechars default", promptAt + 3000))
    assertNull(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).minResponseChars)
  }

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
    repeat(2) { assertTrue(GatewayController.handle(context, invocation)) }
    val prefix = "!gateway resend "
    fun resend(sender: RecipientId, time: Long) = incoming(sender, room.groupId, prefix + "\uFFFC", time, mentions = listOf(Mention(applicant, prefix.length, 1)))
    assertTrue(GatewayController.handle(context, resend(admin, 101)))
    assertEquals(3, sent.size)
    assertEquals(3, sent.map { it.sentTimeMillis }.distinct().size)
    sent.drop(1).forEach {
      assertEquals(original.body, it.body)
      assertEquals(applicant, it.mentions.single().recipientId)
      assertEquals(setOf(applicant, admin), GatewayAudience.targets(context, audienceOf(it), it.threadRecipient))
      assertEquals(request.id to "spam_resend", store.outgoingRequest(it.sentTimeMillis))
    }
    assertEquals(request.version, store.request(request.id)!!.version)
    assertTrue(GatewayController.handle(context, incoming(peer, room.groupId, "!question", 102)))
    assertTrue(GatewayController.handle(context, resend(peer, 103)))
    assertTrue(GatewayController.handle(context, incoming(applicant, body = "!question", timestamp = 104)))
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 105, receivedTime = request.data.getLong("promptAt") - 1)))
    demote(room, admin)
    assertTrue(GatewayController.handle(context, resend(admin, 106)))
    update(request.source, "throttle", "1")
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 107)))
    update(request.source, "throttle", "0")
    store.finish(request, "externally_approved")
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 108)))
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
    fun pending(group: RecipientTestRule.TestGroupInfo, generation: Long) {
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
      assertTrue(GatewayController.handle(context, id))
    }
    resend(admin, 100)
    assertEquals(one.id, store.outgoingRequest(sent.single().sentTimeMillis)?.first)
    sent.clear()
    resend(roomAdmin, 101)
    assertEquals(listOf(one.id, two.id), sent.map { store.outgoingRequest(it.sentTimeMillis)?.first })
    sent.clear()
    assertTrue(GatewayController.handle(context, incoming(applicant, first.groupId, "!question", 102)))
    assertTrue(sent.isEmpty())
    pending(first, 2)
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 103)))
    assertEquals(two.id, store.outgoingRequest(sent.single().sentTimeMillis)?.first)
    assertEquals("", audienceOf(sent.single()))
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!question", false)
    document.setCommandsActive("!gateway", false)
    xml = document.toXml()
    sent.clear()
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 104)))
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
    repeat(2) { assertTrue(GatewayController.handle(context, invocation)) }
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

    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 302)))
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
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 500)))
    val repeat = sent.single()
    assertTrue(GatewayRuntime.maySend(context, repeat.sentTimeMillis))
    assertTrue(store.save(request, request.transition { it.put("removalMillis", 1) }))
    assertFalse(GatewayRuntime.maySend(context, repeat.sentTimeMillis))
    assertTrue(GatewayController.handle(context, incoming(applicant, room.groupId, "!question", 501)))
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
    val reply = GatewayController.concatenate(listOf(first, first, second, outsider).map {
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
    GatewayController.handle(context, incoming(sourceAdmin, room.groupId, "!gateway isolateusers enable"))
    assertTrue(sent.isEmpty())
    GatewayController.handle(context, incoming(roomAdmin, room.groupId, "!gateway isolateusers enable", 101))
    assertEquals(roomAdmin, sent.single().threadRecipient.id)
    val message = incoming(applicant, room.groupId, "!hello", System.currentTimeMillis())
    observe(message)
    assertEquals(setOf(peer), GatewayIsolation.targets(context, message, fresh = true))
    assertEquals(1, jobs.filterIsInstance<org.thoughtcrime.securesms.jobs.GatewayIsolationDeleteJob>().size)
    assertEquals("!hello", SignalDatabase.messages.getMessageRecord(message).body)
    GatewayController.handle(context, incoming(roomAdmin, room.groupId, "!gateway isolateusers disable", 102))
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
    val job = org.thoughtcrime.securesms.jobs.GatewayIsolationDeleteJob.create(context, messageId)!!
    val restored = org.thoughtcrime.securesms.jobs.GatewayIsolationDeleteJob.Factory().create(job.parameters, job.serialize())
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
      val noTargets = org.thoughtcrime.securesms.jobs.GatewayIsolationDeleteJob.Factory().create(restored.parameters, restored.serialize())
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

  @Test fun `review timing commands require source administration confirm privately and restore defaults`() {
    val admin = recipients.createRecipient("Admin")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(admin, applicant)
    demote(room, applicant)
    waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    acceptConfigurationWrites()
    GatewayController.handle(context, incoming(applicant, room.groupId, "!gateway autodeny 24"))
    assertTrue(sent.isEmpty())
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway adminreminder 6", 101))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway autodeny 48", 102))
    var policy = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString())
    assertEquals(6L, policy.adminReminderHours)
    assertEquals(48L, policy.autoDenyHours)
    assertTrue(sent.all { it.threadRecipient.id == admin })
    assertTrue(sent.last().body.contains("Automatic denial period after screening"))
    val status = privateGatewayStatus(admin, room.groupId, 103)
    assertTrue(status.contains("after 6 hours"))
    assertTrue(status.contains("after 48 hours"))
    assertTrue(status.contains("!gateway adminreminder"))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway autodeny 6", 104))
    assertTrue(sent.last().body.contains("Administrator reminder must precede automatic denial"))
    assertEquals(48L, GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).autoDenyHours)
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway adminreminder default", 105))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway autodeny default", 106))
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

  private fun questionReview(room: RecipientTestRule.TestGroupInfo, applicant: RecipientId, question: String = "Why would you like to join?"): GatewayRequest {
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

  private fun read(sender: RecipientId, timestamp: Long) {
    val recipient = Recipient.resolved(sender)
    val metadata = EnvelopeMetadata(recipient.requireServiceId(), null, 1, false, null, Recipient.self().requireServiceId(), CiphertextMessage.WHISPER_TYPE)
    val content = Content(receiptMessage = ReceiptMessage(type = ReceiptMessage.Type.READ, timestamp = listOf(timestamp)))
    ReceiptMessageProcessor.process(recipient, Envelope(clientTimestamp = System.currentTimeMillis()), content, metadata, null, OneTimeBatchCache())
  }

  private fun waitingForResponse(source: RecipientTestRule.TestGroupInfo, room: RecipientTestRule.TestGroupInfo, applicant: RecipientId, promptAt: Long): GatewayRequest {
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

  private fun observe(messageId: Long) = GatewayRuntime.work(context, 0, "", emptyList(), messageId)

  private fun runHelpEdits() {
    val job = jobs.filterIsInstance<GatewayHelpJob>().last()
    val root = JsonJobData.deserialize(job.serialize()).getLong("root")
    SignalDatabase.messages.markAsSent(root)
    job.setContext(context)
    assertTrue(job.run().isSuccess)
  }

  private fun pollBackoff(result: Job.Result): Long = Job.Result::class.java.getDeclaredMethod("getBackoffInterval").apply { isAccessible = true }.invoke(result) as Long
  private fun queuePriority(job: Job): Int = Job.Parameters::class.java.getDeclaredMethod("getQueuePriority").apply { isAccessible = true }.invoke(job.parameters) as Int

  private fun image(quoted: Boolean = false): Attachment = PointerAttachment(
    contentType = "image/jpeg", transferState = AttachmentTable.TRANSFER_PROGRESS_PENDING, size = 0, fileName = "photo.jpg",
    cdn = Cdn.CDN_0, location = "123", key = null, iv = null, digest = null, incrementalDigest = null,
    incrementalMacChunkSize = 0, fastPreflightId = null, voiceNote = false, borderless = false, videoGif = false,
    width = 100, height = 100, uploadTimestamp = 0, caption = null, stickerLocator = null, blurHash = null, uuid = null, quote = quoted
  )

  private fun privateGatewayStatus(admin: RecipientId, group: GroupId, timestamp: Long): String {
    val before = sent.size
    assertTrue(GatewayController.handle(context, incoming(admin, group, "!gateway", timestamp)))
    val pages = sent.drop(before)
    assertTrue(pages.isNotEmpty() && pages.all { it.threadRecipient.id == admin })
    return pages.joinToString("\n") { it.body }
  }

  private fun audienceOf(message: OutgoingMessage): String {
    val id = SignalDatabase.messages.getMessageFor(message.sentTimeMillis, Recipient.self().id)!!.id
    return GatewayAudience.metadata(context, id)
  }

  private fun blocklistInput(sender: RecipientId, group: GroupId?, target: RecipientId, admin: Boolean = false, timestamp: Long = 100): Long {
    val prefix = if (admin) "!blocklist add admin " else "!blocklist add "
    return incoming(sender, group, "${prefix}\uFFFC", timestamp, mentions = listOf(Mention(target, prefix.length, 1)))
  }

  private fun contactInput(sender: RecipientId, target: ACI, timestamp: Long, group: GroupId? = null): Long {
    val card = Contact(null, null, emptyList(), emptyList(), emptyList(), null, aci = target.toString())
    return incoming(sender, group, "", timestamp, contacts = listOf(card))
  }

  private fun quoteFor(messageId: Long): QuoteModel {
    val original = SignalDatabase.messages.getMessageRecord(messageId)
    return QuoteModel(original.dateSent, original.fromRecipient.id, original.body, QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
  }

  private fun incoming(sender: RecipientId, group: GroupId? = null, body: String, timestamp: Long = 100,
                       quote: QuoteModel? = null, attachments: List<Attachment> = emptyList(), receivedTime: Long = System.currentTimeMillis(), mentions: List<Mention> = emptyList(), previews: List<LinkPreview> = emptyList(), contacts: List<Contact> = emptyList()): Long = SignalDatabase.messages.insertMessageInbox(
    IncomingMessage(type = MessageType.NORMAL, from = sender, sentTimeMillis = timestamp, serverTimeMillis = timestamp,
      receivedTimeMillis = receivedTime, groupId = group, body = body, isUnidentified = true, quote = quote, attachments = attachments, mentions = mentions, linkPreviews = previews, sharedContacts = contacts)
  ).get().messageId

  private fun acceptConfigurationWrites() {
    every { GitHubAutoReply.updateConfiguration(any(), any()) } answers {
      val latest = CommandDocument.parse(xml)
      secondArg<(CommandDocument) -> Boolean>().invoke(latest)
      xml = latest.toXml()
    }
  }

  private fun configureSource(group: RecipientTestRule.TestGroupInfo) {
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_SOURCE_ID_HEX", group.groupId.toString())
  }
  private fun configureMissingSource(key: GroupMasterKey = GroupMasterKey(ByteArray(GroupMasterKey.SIZE))): String {
    val source = GroupId.v2(key).toString()
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_SOURCE_ID_HEX", source)
    update(source, "groupid", source)
    update(source, "admin", "1")
    update(source, "enabled", "1")
    return source
  }
  private fun update(id: String, field: String, value: String) {
    val document = CommandDocument.parse(xml)
    GatewayConfiguration.set(document, id, field, value)
    xml = document.toXml()
  }
  private fun rename(group: RecipientTestRule.TestGroupInfo, name: String) {
    val current = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, current.copy(title = name), null)
  }
  private fun demote(group: RecipientTestRule.TestGroupInfo, member: RecipientId) {
    val current = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(member).requireAci().toByteString()
    SignalDatabase.groups.update(group.groupId, current.copy(members = current.members.map { if (it.aciBytes == aci) it.copy(role = Member.Role.DEFAULT) else it }), null)
  }
  private fun templateFile(path: String = "gateway/gateway.template.xml"): File = listOf(File("docs/$path"), File("../docs/$path")).first { it.exists() }
}
