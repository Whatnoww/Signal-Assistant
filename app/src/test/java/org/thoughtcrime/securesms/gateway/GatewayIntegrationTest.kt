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
import org.signal.core.models.recipients.RecipientId
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedBannedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.signal.network.exceptions.NonSuccessfulResponseCodeException
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.PointerAttachment
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.github.CommandDocument
import org.thoughtcrime.securesms.github.CommandsSnapshot
import org.thoughtcrime.securesms.github.GitHubAutoReply
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.jobs.GatewayDmScanRefreshJob
import org.thoughtcrime.securesms.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.jobs.GatewayRequestPollJob
import org.thoughtcrime.securesms.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.jobs.GatewayHelpJob
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.signal.remoteconfig.RemoteConfig
import java.io.File
import java.util.Optional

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
    every { GroupTable.getCachedBlocklist() } answers { cachedBlocklist }
    every { GroupTable.getBlocklist(any()) } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    mockkStatic(GroupManager::class)
    justRun { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) }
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
    unmockkStatic(MessageSender::class)
    unmockkStatic(GroupManager::class)
    unmockkStatic(GatewayGroupActions::class)
    unmockkObject(GroupTable.Companion)
    unmockkObject(GitHubAutoReply)
    unmockkObject(GatewayDatabase.Companion)
    context.getDatabasePath(GatewayDatabase.NAME).delete()
    db.close()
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
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!gateway")))
    assertEquals(admin, sent.single().threadRecipient.id)
    assertTrue(sent.single().body.contains("not configured"))
    assertTrue(sent.single().body.contains("<silent>1</silent>"))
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
    assertTrue(GatewayController.handle(context, incoming(admin, group.groupId, "!gateway")))
    assertTrue(sent.single().body.contains("[silent]"))
    assertEquals(admin, sent.single().threadRecipient.id)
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
    GatewayController.handle(context, incoming(admin, group.groupId, "!help", 101))
    runHelpEdits()
    assertTrue(sent.last().body.contains("Gateway source controls"))
    assertTrue(sent.last().body.contains("!scan"))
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
    demote(first, firstAdmin)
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
    GatewayController.handle(context, incoming(reviewer, room.groupId, "!gateway", 103))
    assertTrue(sent.last().body.contains("Mode 2 (1 linked source)"))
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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway", 101))
    assertEquals(admin, sent.last().threadRecipient.id)
    assertTrue(sent.last().body.contains("Media deletion in Gateway review room: disabled"))
    assertTrue(sent.last().body.contains("!gateway deletemedia"))

    listOf("enable", "disable").forEachIndexed { index, toggle ->
      GatewayController.handle(context, incoming(admin, room.groupId, "!gateway deletemedia $toggle", 102L + index * 2))
      val updated = GatewayConfiguration.parse(CommandDocument.parse(xml))
      assertEquals(toggle == "enable", updated.groups.getValue(room.groupId.toString()).deleteMedia)
      assertFalse(updated.groups.getValue(source.groupId.toString()).deleteMedia)
      assertEquals(admin, sent.last().threadRecipient.id)
      assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
      GatewayController.handle(context, incoming(admin, room.groupId, "!gateway", 103L + index * 2))
      assertTrue(sent.last().body.contains("Media deletion in Gateway review room: ${if (toggle == "enable") "enabled" else "disabled"}"))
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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway", 101))
    assertTrue(sent.last().body.contains("Media deletion in Unlisted lobby: enabled"))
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

  @Test fun `a plain text URL without a native preview remains a qualifying text response`() {
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    val request = waitingForResponse(room, room, applicant, System.currentTimeMillis() - 20000)
    update(room.groupId.toString(), "deletemedia", "1")
    observe(incoming(applicant, room.groupId, "I found the group on https://example.org/", System.currentTimeMillis()))
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(request.id)!!.phase)
    assertTrue(jobs.filterIsInstance<AdminDeleteSendJob>().isEmpty())
    assertEquals(2, sent.size)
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
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), source.masterKey, any()) }
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), room.masterKey, any()) }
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
    every { GroupManager.forceSanityUpdateFromServer(any(), source.masterKey, any()) } answers {
      SignalDatabase.groups.update(source.groupId, current.copy(requestingMembers = listOf(
        DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 1)
      )), null)
    }
    assertTrue(GatewayRequestPollJob().also { it.setContext(context) }.run().isRetry)
    assertEquals(1L, store.requests().single().number)
    assertEquals(Recipient.resolved(applicant).requireAci().toString(), store.requests().single().aci)
  }

  @Test fun `polling discovers pending members in a bot-admin group without Gateway configuration or chat traffic`() {
    val applicant = recipients.createRecipient("Applicant")
    val group = recipients.createGroup()
    val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    every { GroupManager.forceSanityUpdateFromServer(any(), group.masterKey, any()) } answers {
      SignalDatabase.groups.update(group.groupId, state.copy(requestingMembers = listOf(
        DecryptedRequestingMember(aciBytes = Recipient.resolved(applicant).requireAci().toByteString(), timestamp = 123)
      )), null)
    }
    assertTrue(GatewayRequestPollJob().also { it.setContext(context) }.run().isRetry)
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), group.masterKey, any()) }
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
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), source.masterKey, any()) }
    update(source.groupId.toString(), "throttle", "0")
    val document = CommandDocument.parse(xml)
    val defaults = document.document.documentElement.direct("gateway")!!.direct("defaults")!!
    (defaults.direct("joinpollseconds") ?: document.document.createElement("joinpollseconds").also(defaults::appendChild)).textContent = "0"
    xml = document.toXml()
    assertTrue(job.run().isSuccess)
    verify(exactly = 0) { GroupManager.forceSanityUpdateFromServer(any(), source.masterKey, any()) }
  }

  @Test fun `one unavailable source does not block other request refreshes and restored jobs use current timing`() {
    val applicant = recipients.createRecipient("Applicant")
    val first = recipients.createGroup()
    val second = recipients.createGroup()
    val room = recipients.createGroup(applicant)
    waitingForResponse(first, room, applicant, System.currentTimeMillis() - 20000)
    waitingForResponse(second, room, applicant, System.currentTimeMillis() - 20000)
    every { GroupManager.forceSanityUpdateFromServer(any(), first.masterKey, any()) } throws java.io.IOException("Unavailable")
    val job = GatewayRequestPollJob()
    val restored = GatewayRequestPollJob.Factory().create(job.parameters, job.serialize()).also { it.setContext(context) }
    val result = restored.run()
    assertTrue(result.isRetry)
    assertEquals(30000L, pollBackoff(result))
    verify(exactly = 1) { GroupManager.forceSanityUpdateFromServer(any(), second.masterKey, any()) }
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
    every { GroupManager.forceSanityUpdateFromServer(any(), any(), any()) } throws NonSuccessfulResponseCodeException(429, "Rate limited", "", mapOf("Retry-After" to "120"))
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
    listOf("!groupid", "!scan", "!approve @user", "!deny @user", "!gateway -", "!gateway help", "!gateway enable", "!gateway group",
      "!gateway admin ", "!gateway mode 1", "!gateway mode 2", "!gateway spamtext", "!gateway mentionadmins", "!gateway minresponsechars",
      "!gateway reminder", "!gateway removal", "!gateway adminreminder", "!gateway autodeny", "!gateway deletemedia",
      "!gateway isolateusers", "!gateway admit").forEach { command ->
      assertTrue("Missing description of $command", reference.lines().any { command in it && it.substringAfter(" - ", "").isNotBlank() })
    }
    assertFalse(reference.contains("!admin"))
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!deny", false)
    document.setCommandsActive("!scan", false)
    xml = document.toXml()
    sent.clear()
    GatewayController.handle(context, incoming(admin, source.groupId, "!gateway", 101))
    assertTrue(sent.any { it.body.contains("!approve") })
    assertFalse(sent.any { it.body.contains("!deny") || it.body.contains("!scan") })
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

  @Test fun `text replies quoting the prompt or another message satisfy screening and notify against the answer`() {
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
      assertEquals(promptAt + 1000, sent.last().outgoingQuote!!.id)
      assertEquals(applicant, sent.last().outgoingQuote!!.author)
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
    val third = waitingForResponse(recipients.createGroup(), room, applicant, promptAt + 2000)
    observe(answerId) // Replayed older work cannot satisfy the new prompt.
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(third.id)!!.phase)
    assertEquals(3, sent.size)

    val laterAnswer = incoming(applicant, room.groupId, "Another answer", promptAt + 3000, quote = quote, receivedTime = promptAt + 3000)
    observe(laterAnswer)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(third.id)!!.phase)
    assertEquals(laterAnswer, store.request(third.id)!!.data.getLong("replyId"))
    assertEquals(5, sent.size)
    assertEquals(promptAt + 3000, sent.last().outgoingQuote!!.id)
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
    val notice = SignalDatabase.messages.getMessageFor(sent.last().sentTimeMillis, Recipient.self().id)!!
    assertEquals(setOf(admin), GatewayAudience.targets(context, GatewayAudience.metadata(context, notice.id), sent.last().threadRecipient))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway minresponsechars default", promptAt + 3000))
    assertNull(GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).minResponseChars)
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
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway", 103))
    assertTrue(sent.last().body.contains("after 6 hours"))
    assertTrue(sent.last().body.contains("after 48 hours"))
    assertTrue(sent.last().body.contains("!gateway adminreminder"))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway autodeny 6", 104))
    assertTrue(sent.last().body.contains("Administrator reminder must precede automatic denial"))
    assertEquals(48L, GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString()).autoDenyHours)
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway adminreminder default", 105))
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway autodeny default", 106))
    policy = GatewayConfiguration.parse(CommandDocument.parse(xml)).groups.getValue(room.groupId.toString())
    assertNull(policy.adminReminderHours)
    assertNull(policy.autoDenyHours)
    GatewayController.handle(context, incoming(admin, room.groupId, "!gateway", 107))
    assertTrue(sent.last().body.contains("after 12 hours"))
    assertTrue(sent.last().body.contains("after 72 hours"))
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

  private fun incoming(sender: RecipientId, group: GroupId? = null, body: String, timestamp: Long = 100,
                       quote: QuoteModel? = null, attachments: List<Attachment> = emptyList(), receivedTime: Long = System.currentTimeMillis(), mentions: List<Mention> = emptyList(), previews: List<LinkPreview> = emptyList()): Long = SignalDatabase.messages.insertMessageInbox(
    IncomingMessage(type = MessageType.NORMAL, from = sender, sentTimeMillis = timestamp, serverTimeMillis = timestamp,
      receivedTimeMillis = receivedTime, groupId = group, body = body, isUnidentified = true, quote = quote, attachments = attachments, mentions = mentions, linkPreviews = previews)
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
  private fun templateFile(): File = listOf(File("docs/gateway/gateway.template.xml"), File("../docs/gateway/gateway.template.xml")).first { it.exists() }
}
