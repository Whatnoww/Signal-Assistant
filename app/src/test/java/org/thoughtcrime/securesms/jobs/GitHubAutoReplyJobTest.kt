/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import android.app.Application
import android.net.Uri
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.RecipientTable.RegisteredState
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.gateway.GatewayDefaults
import org.thoughtcrime.securesms.gateway.GatewayGroup
import org.thoughtcrime.securesms.gateway.GatewayPhase
import org.thoughtcrime.securesms.gateway.GatewayRequest
import org.thoughtcrime.securesms.gateway.GatewayRuntime
import org.thoughtcrime.securesms.gateway.GatewayStore
import org.thoughtcrime.securesms.github.AdminCommands
import org.thoughtcrime.securesms.github.CommandDocument
import org.thoughtcrime.securesms.github.CommandReply
import org.thoughtcrime.securesms.github.CommandStyle
import org.thoughtcrime.securesms.github.CommandStyleRange
import org.thoughtcrime.securesms.github.CommandsSnapshot
import org.thoughtcrime.securesms.github.GitHubAutoReply
import org.thoughtcrime.securesms.github.GitHubCommandsRepository
import org.thoughtcrime.securesms.github.GroupScanCommand
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testing.GroupTestingUtils.TestGroupInfo
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.signal.remoteconfig.RemoteConfig

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class GitHubAutoReplyJobTest {
  @get:Rule
  val recipients = RecipientTestRule()

  private val sentMessages = mutableListOf<OutgoingMessage>()
  private val reply = CommandReply("Group Chats", emptyList(), emptyList())
  private lateinit var gatewayDb: org.thoughtcrime.securesms.testing.JdbcSqliteDatabase

  @Before
  fun setUp() {
    gatewayDb = org.thoughtcrime.securesms.testing.JdbcSqliteDatabase.createInMemory()
    org.thoughtcrime.securesms.gateway.GatewayStore.createSchema(gatewayDb)
    mockkObject(org.thoughtcrime.securesms.gateway.GatewayDatabase.Companion)
    every { org.thoughtcrime.securesms.gateway.GatewayDatabase.get(any()) } returns org.thoughtcrime.securesms.gateway.GatewayStore(gatewayDb)
    mockkObject(GitHubAutoReply)
    // This suite verifies the legacy reply/scan path. Do not read the deployment
    // XML or open Gateway's Android SQLCipher store from the host JVM.
    every { GitHubAutoReply.configurationDocument(any(), any()) } returns CommandDocument.parse("<commands/>")
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } returns org.thoughtcrime.securesms.github.CommandsSnapshot("<commands/>", "empty-commands", null)
    every { GitHubAutoReply.isCommandCandidate(any()) } answers { AdminCommands.isCandidate(firstArg()) || CommandDocument.isCommandCandidate(firstArg()) }
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns null
    every { GitHubAutoReply.needsRefresh(any()) } returns true
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply
    mockkObject(GroupTable.Companion)
    every { GroupTable.getCachedBlocklist() } returns emptySet()
    every { GroupTable.getBlocklist(any()) } returns emptySet()
    mockkStatic(MessageSender::class)
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } returns 1L
    every { MessageSender.sendAssistantGroupReply(any(), any(), any(), any()) } answers {
      MessageSender.send(firstArg(), secondArg(), thirdArg(), MessageSender.SendType.SIGNAL, null, null)
    }
    every { RemoteConfig.regularDeleteThreshold } returns 86_400L
    every { RemoteConfig.adminDeleteThreshold } returns 86_400L
  }

  @After
  fun tearDown() {
    unmockkObject(org.thoughtcrime.securesms.gateway.GatewayDatabase.Companion)
    gatewayDb.close()
    RuntimeEnvironment.getApplication().getDatabasePath(org.thoughtcrime.securesms.gateway.GatewayDatabase.NAME).delete()
    unmockkObject(GitHubAutoReply)
    unmockkObject(GroupTable.Companion)
    unmockkStatic(MessageSender::class)
  }

  @Test
  fun `accepted Signal-only contact receives reply in the same chat`() {
    val contact = recipients.createRecipient("Accepted Contact")
    runJob(insertRequest(contact))
    assertEquals("Group Chats", sentMessages.single().body)
    assertEquals(contact, sentMessages.single().threadRecipient.id)
  }

  @Test
  fun `phone address book contact is eligible without Signal profile sharing`() {
    val id = recipients.createRecipient("Phone Contact", profileSharing = false)
    val requestId = insertRequest(id)
    val contact = Recipient(id = id, isResolving = false, registeredValue = RegisteredState.REGISTERED, contactUri = Uri.parse("content://contacts/1"))
    val threadId = SignalDatabase.messages.getMessageRecord(requestId).threadId
    assertTrue(GitHubAutoReplyJob.canReply(contact, threadId))
  }

  @Test
  fun `pending message request does not fetch commands or send a reply`() {
    val stranger = recipients.createRecipient("Unknown Sender", profileSharing = false)
    val requestId = insertRequest(stranger)
    val threadId = SignalDatabase.messages.getMessageRecord(requestId).threadId
    assertFalse(RecipientUtil.isMessageRequestAccepted(threadId, Recipient.resolved(stranger)))
    runJob(requestId)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `previous outgoing message without contact status does not qualify`() {
    val stranger = recipients.createRecipient("Previous Conversation", profileSharing = false)
    SignalDatabase.messages.markAsSent(recipients.insertOutgoingMessage(stranger))
    val requestId = insertRequest(stranger)
    val threadId = SignalDatabase.messages.getMessageRecord(requestId).threadId
    assertTrue(RecipientUtil.isMessageRequestAccepted(threadId, Recipient.resolved(stranger)))
    runJob(requestId)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `sharing a group does not qualify a stranger for direct replies`() {
    val stranger = recipients.createRecipient("Group Member", profileSharing = false)
    recipients.createGroup(stranger)
    runJob(insertRequest(stranger))
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `hidden contact does not fetch commands or send a reply`() {
    val contact = recipients.createRecipient("Hidden Contact")
    val requestId = insertRequest(contact)
    SignalDatabase.recipients.markHidden(contact)
    Recipient.live(contact).refresh()
    runJob(requestId)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `contact removed while fetching commands does not receive a reply`() {
    val contact = recipients.createRecipient("Removed Contact")
    val requestId = insertRequest(contact)
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers {
      SignalDatabase.recipients.setProfileSharing(contact, false)
      Recipient.live(contact).refresh()
      reply
    }
    runJob(requestId)
    verify(exactly = 1) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `contact blocked while fetching commands does not receive a reply`() {
    val contact = recipients.createRecipient("Blocked Contact")
    val requestId = insertRequest(contact)
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers {
      SignalDatabase.recipients.setBlocked(contact, true, System.currentTimeMillis())
      Recipient.live(contact).refresh()
      reply
    }
    runJob(requestId)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `accepted group may reply to a member who is not a direct contact`() {
    val member = recipients.createRecipient("Group Member", profileSharing = false)
    val group = recipients.createGroup(member)
    runJob(insertRequest(member, group.groupId))
    assertEquals(group.recipientId, sentMessages.single().threadRecipient.id)
  }

  @Test
  fun `admin command uses stored sender ACI and current group without cached replies or refresh`() {
    val member = recipients.createRecipient("Admin", profileSharing = false)
    val group = recipients.createGroup(member)
    val senderAci = Recipient.resolved(member).requireAci().toString()
    val input = "!admin group enable autoupdate " + "Long group description ".repeat(4).trim()
    every { GitHubAutoReply.getAdminReply(any(), input, senderAci, group.groupId.toString()) } returns reply.copy(text = "Enabled autoupdate")
    runJob(insertRequest(member, group.groupId, input))
    assertEquals("Enabled autoupdate", sentMessages.single().body)
    assertEquals(group.recipientId, sentMessages.single().threadRecipient.id)
    verify(exactly = 1) { GitHubAutoReply.getAdminReply(any(), input, senderAci, group.groupId.toString()) }
    verify(exactly = 0) { GitHubAutoReply.getCachedReplyFor(any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.needsRefresh(any()) }
  }

  @Test
  fun `owner group move uses the requesting chat and preserves the directory entry`() {
    val owner = recipients.createRecipient("Owner", profileSharing = false)
    val group = recipients.createGroup(owner)
    val other = recipients.createGroup(owner)
    val input = "!admin group move Live Music"
    val directory = CommandDocument.parse(
      """
        <commands><command><active>1</active><triggers><trigger>!groups</trigger></triggers><response><groups>
          <category name="Old">
            <group><groupid>${group.groupId}</groupid><description>Moving</description><autoupdate>0</autoupdate><silent>1</silent></group>
            <group><groupid>${other.groupId}</groupid><description>Staying</description><autoupdate>1</autoupdate><link>https://signal.group/#other</link></group>
          </category>
          <category name="Live Music"/>
        </groups></response></command></commands>
      """.trimIndent()
    )
    val before = directory.listedGroups(group.groupId.toString()).single()
    val repository = mockk<GitHubCommandsRepository>()
    every { repository.update(any(), any()) } answers {
      val edit = secondArg<(CommandDocument) -> Boolean>()
      assertTrue(edit(directory))
      CommandsSnapshot(directory.toXml(), "new", null)
    }
    val commands = AdminCommands(Recipient.resolved(owner).requireAci().toString(), true, { repository }, { error("Move does not need a new link") }, {})
    every { GitHubAutoReply.getAdminReply(any(), input, any(), any()) } answers {
      commands.reply(secondArg(), thirdArg(), arg<String?>(3))
    }

    runJob(insertRequest(owner, group.groupId, input))

    assertEquals(group.recipientId, sentMessages.single().threadRecipient.id)
    assertEquals("Moved this group to the last entry in Live Music.", sentMessages.single().body)
    val categories = directory.document.getElementsByTagName("category")
    assertTrue(other.groupId.toString() in categories.item(0).textContent)
    assertTrue(group.groupId.toString() in categories.item(1).textContent)
    assertEquals(before, directory.listedGroups(group.groupId.toString()).single())
  }

  @Test
  fun `admin authorization errors return in the requesting group`() {
    val member = recipients.createRecipient("Other Sender", profileSharing = false)
    val group = recipients.createGroup(member)
    val senderAci = Recipient.resolved(member).requireAci().toString()
    val input = "!admin disable all"
    every { GitHubAutoReply.getAdminReply(any(), input, senderAci, group.groupId.toString()) } returns reply.copy(text = "Error: only the configured admin ACI can use !admin commands.")
    runJob(insertRequest(member, group.groupId, input))
    assertTrue(sentMessages.single().body.startsWith("Error:"))
    assertEquals(group.recipientId, sentMessages.single().threadRecipient.id)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
  }

  @Test
  fun `blocked group cannot execute admin commands`() {
    val member = recipients.createRecipient("Admin", profileSharing = false)
    val group = recipients.createGroup(member)
    SignalDatabase.recipients.setBlocked(group.recipientId, true, System.currentTimeMillis())
    Recipient.live(group.recipientId).refresh()
    runJob(insertRequest(member, group.groupId, "!admin disable all"))
    verify(exactly = 0) { GitHubAutoReply.getAdminReply(any(), any(), any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `unaccepted group does not fetch commands or send a reply`() {
    val member = recipients.createRecipient("Group Member", profileSharing = false)
    val group = recipients.createGroup(member)
    SignalDatabase.recipients.setProfileSharing(group.recipientId, false)
    Recipient.live(group.recipientId).refresh()
    val requestId = insertRequest(member, group.groupId)
    val threadId = SignalDatabase.messages.getMessageRecord(requestId).threadId
    assertFalse(RecipientUtil.isMessageRequestAccepted(threadId, Recipient.resolved(group.recipientId)))
    runJob(requestId)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `group left while fetching commands does not receive a reply`() {
    val member = recipients.createRecipient("Group Member")
    val group = recipients.createGroup(member)
    val requestId = insertRequest(member, group.groupId)
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers {
      SignalDatabase.groups.setMember(group.groupId, false)
      Recipient.live(group.recipientId).refresh()
      reply
    }
    runJob(requestId)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `cached response sends before any refresh and schedules follow-up`() {
    val contact = recipients.createRecipient("Cached Contact")
    val jobs = mutableListOf<Job>()
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns reply
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers { error("Network refresh must not delay cached send") }
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } answers {
      SignalDatabase.messages.insertMessageOutbox(secondArg(), thirdArg())
      thirdArg<Long>()
    }
    justRun { AppDependencies.jobManager.add(capture(jobs)) }
    runJob(insertRequest(contact))
    assertEquals("Group Chats", sentMessages.single().body)
    assertEquals(1, jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().size)
  }

  @Test
  fun `fresh cached response sends without fetching or scheduling a refresh`() {
    val contact = recipients.createRecipient("Cached Contact")
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns reply
    every { GitHubAutoReply.needsRefresh(any()) } returns false
    runJob(insertRequest(contact))
    assertEquals(1, sentMessages.size)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
  }

  @Test
  fun `background refresh edits original reply when text changes`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply.copy(text = "New group links")
    val result = refreshJob(requestId, replyId).run()
    assertTrue(result.isSuccess)
    assertEquals("New group links", sentMessages.single().body)
    assertEquals(replyId, sentMessages.single().messageToEdit)
  }

  @Test
  fun `background refresh edits formatting changes too`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply.copy(styles = listOf(CommandStyleRange(CommandStyle.BOLD, 0, 5)))
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    assertEquals(replyId, sentMessages.single().messageToEdit)
    assertEquals(1, sentMessages.single().bodyRanges!!.ranges.size)
  }

  @Test
  fun `unchanged refresh sends no edit or duplicate message`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `refresh waits for initial delivery before fetching or editing`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    assertTrue(refreshJob(requestId, replyId).run().isRetry)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `contact blocked during background refresh receives no edit`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers {
      SignalDatabase.recipients.setBlocked(contact, true, System.currentTimeMillis())
      Recipient.live(contact).refresh()
      reply.copy(text = "Changed")
    }
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `deleted reply cannot be revived by a background refresh`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(replyId), recipients.self)
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `manual edit prevents the background job from overwriting the reply`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    val threadId = SignalDatabase.messages.getMessageRecord(requestId).threadId
    SignalDatabase.messages.insertMessageOutbox(
      OutgoingMessage(
        threadRecipient = Recipient.resolved(contact),
        sentTimeMillis = System.currentTimeMillis() + 1,
        body = "My manual edit",
        isSecure = true,
        messageToEdit = replyId
      ),
      threadId
    )
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `command disabled during refresh does not produce another reply or edit`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns null
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `another completed refresh supplies updated content without a second fetch`() {
    val contact = recipients.createRecipient("Contact")
    val requestId = insertRequest(contact)
    val replyId = recipients.insertOutgoingMessage(contact, reply.text)
    SignalDatabase.messages.markAsSent(replyId)
    every { GitHubAutoReply.needsRefresh(any()) } returns false
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns reply.copy(text = "Already refreshed")
    assertTrue(refreshJob(requestId, replyId).run().isSuccess)
    assertEquals("Already refreshed", sentMessages.single().body)
    assertEquals(replyId, sentMessages.single().messageToEdit)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
  }

  @Test
  fun `scan in direct chat is silently ignored without reading either cache`() {
    val contact = recipients.createRecipient("Contact")
    runJob(insertRequest(contact, body = "!scan"))
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 0) { GitHubAutoReply.getCachedReplyFor(any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    verify(exactly = 0) { GroupTable.getCachedBlocklist() }
  }

  @Test
  fun `scan from ordinary member or outsider is silently ignored`() {
    val member = recipients.createRecipient("Member")
    val outsider = recipients.createRecipient("Outsider")
    val group = recipients.createGroup(member)
    demote(group, member)
    runJob(insertRequest(member, group.groupId, "!scan"))
    runJob(insertRequest(outsider, group.groupId, "!scan"))
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 0) { GitHubAutoReply.getCachedReplyFor(any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    verify(exactly = 0) { GroupTable.getCachedBlocklist() }
  }

  @Test
  fun `admin scan uses cached configuration and blocklist before scheduling background refresh`() {
    val admin = recipients.createRecipient("Admin")
    val blocked = recipients.createRecipient("Blocked Member")
    val group = recipients.createGroup(admin, blocked)
    val aci = Recipient.resolved(blocked).requireAci().toString()
    val jobs = mutableListOf<Job>()
    every { GitHubAutoReply.getCachedReplyFor(any(), "!scan") } returns reply
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers { error("Must send the cached scan first") }
    every { GroupTable.getCachedBlocklist() } returns setOf(aci)
    every { GroupTable.getBlocklist(any()) } answers { error("Initial scan must never download the blocklist") }
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } answers {
      SignalDatabase.messages.insertMessageOutbox(secondArg(), thirdArg())
      thirdArg<Long>()
    }
    justRun { AppDependencies.jobManager.add(capture(jobs)) }

    runJob(insertRequest(admin, group.groupId, "!scan"))

    val sent = sentMessages.single()
    assertEquals("Group Chats\n$aci \uFFFC", sent.body)
    assertEquals(blocked, sent.mentions.single().recipientId)
    assertEquals('\uFFFC', sent.body[sent.mentions.single().start])
    val refresh = jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().single()
    val serialized = org.thoughtcrime.securesms.jobmanager.JsonJobData.deserialize(refresh.serialize())
    assertEquals(CommandReply(sent.body, emptyList(), emptyList(), sent.mentions).contentHash(), serialized.getString("previous_hash"))
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
  }

  @Test
  fun `every scan schedules refresh even with fresh caches`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val jobs = mutableListOf<Job>()
    every { GitHubAutoReply.getCachedReplyFor(any(), "!scan") } returns reply
    every { GitHubAutoReply.needsRefresh(any()) } returns false
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } answers {
      SignalDatabase.messages.insertMessageOutbox(secondArg(), thirdArg())
      thirdArg<Long>()
    }
    justRun { AppDependencies.jobManager.add(capture(jobs)) }
    repeat(2) { runJob(insertRequest(admin, group.groupId, "!scan", timestamp = 100L + it)) }
    assertEquals(2, sentMessages.size)
    assertEquals(2, jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().size)
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
  }

  @Test
  fun `disabled scan sends nothing and never reads blocklist`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    every { GitHubAutoReply.getReplyFor(any(), "!scan") } returns null
    runJob(insertRequest(admin, group.groupId, "!scan"))
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 0) { GroupTable.getCachedBlocklist() }
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
  }

  @Test
  fun `sender demoted during configuration fetch receives no scan`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    every { GitHubAutoReply.getReplyFor(any(), "!scan") } answers {
      demote(group, admin)
      reply
    }
    runJob(insertRequest(admin, group.groupId, "!scan"))
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 0) { GroupTable.getCachedBlocklist() }
  }

  @Test
  fun `scan refresh edits original message with new blocklist matches and native mentions`() {
    val admin = recipients.createRecipient("Admin")
    val blocked = recipients.createRecipient("Blocked")
    val group = recipients.createGroup(admin, blocked)
    val recipient = Recipient.resolved(group.recipientId)
    val initial = GroupScanCommand.reply(reply, GroupScanCommand.authorizedGroup(recipient, Recipient.resolved(admin))!!)
    val requestId = insertRequest(admin, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId, initial.text)
    SignalDatabase.messages.markAsSent(replyId)
    val aci = Recipient.resolved(blocked).requireAci().toString()
    every { GroupTable.getBlocklist(any()) } answers {
      every { GroupTable.getCachedBlocklist() } returns setOf(aci)
      setOf(aci)
    }
    val result = scanRefreshJob(requestId, replyId, initial).run()
    assertTrue(result.isSuccess)
    val edited = sentMessages.single()
    assertEquals(replyId, edited.messageToEdit)
    assertEquals("Group Chats\n$aci \uFFFC", edited.body)
    assertEquals(blocked, edited.mentions.single().recipientId)
  }

  @Test
  fun `unchanged scan refresh produces no edit`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val initial = GroupScanCommand.reply(reply, SignalDatabase.groups.getGroup(group.groupId).get())
    val requestId = insertRequest(admin, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId, initial.text)
    SignalDatabase.messages.markAsSent(replyId)
    assertTrue(scanRefreshJob(requestId, replyId, initial).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 1) { GroupTable.getBlocklist(forceRefresh = true) }
  }

  @Test
  fun `sender demoted during online blocklist check receives no scan edit`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val requestId = insertRequest(admin, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId)
    SignalDatabase.messages.markAsSent(replyId)
    every { GroupTable.getBlocklist(any()) } answers {
      demote(group, admin)
      emptySet()
    }
    assertTrue(scanRefreshJob(requestId, replyId, reply).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `scan refresh from unauthorized sender never checks online`() {
    val member = recipients.createRecipient("Member")
    val group = recipients.createGroup(member)
    demote(group, member)
    val requestId = insertRequest(member, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId)
    SignalDatabase.messages.markAsSent(replyId)
    assertTrue(scanRefreshJob(requestId, replyId, reply).run().isSuccess)
    assertTrue(sentMessages.isEmpty())
    verify(exactly = 0) { GroupTable.getBlocklist(any()) }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
  }

  @Test
  fun `scan refresh adds continuation when online results exceed the inline mention limit`() {
    val admin = recipients.createRecipient("Admin")
    val blocked = (1..60).map { recipients.createRecipient("Member $it") }
    val group = recipients.createGroup(admin, *blocked.toTypedArray())
    val initial = GroupScanCommand.reply(reply, SignalDatabase.groups.getGroup(group.groupId).get())
    val requestId = insertRequest(admin, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId, initial.text)
    SignalDatabase.messages.markAsSent(replyId)
    val blocklist = blocked.map { Recipient.resolved(it).requireAci().toString() }.toSet()
    every { GroupTable.getBlocklist(any()) } answers {
      every { GroupTable.getCachedBlocklist() } returns blocklist
      blocklist
    }
    assertTrue(scanRefreshJob(requestId, replyId, initial).run().isSuccess)
    assertEquals(2, sentMessages.size)
    assertEquals(replyId, sentMessages.first().messageToEdit)
    assertEquals(0L, sentMessages.last().messageToEdit)
    assertEquals(blocked.toSet(), sentMessages.flatMap { it.mentions }.map { it.recipientId }.toSet())
    sentMessages.forEach { assertTrue(it.body.toByteArray(Charsets.UTF_8).size <= 2048) }
  }

  @Test
  fun `scan refresh clears obsolete continuation and round trips its message IDs`() {
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    val requestId = insertRequest(admin, group.groupId, "!scan")
    val replyId = recipients.insertOutgoingMessage(group.recipientId, "Old first page", System.currentTimeMillis())
    val continuationId = recipients.insertOutgoingMessage(group.recipientId, "Old continuation", System.currentTimeMillis() + 1)
    SignalDatabase.messages.markAsSent(replyId)
    SignalDatabase.messages.markAsSent(continuationId)
    val originalJob = GitHubAutoReplyRefreshJob(requestId, replyId, "old-first-hash", listOf(continuationId), listOf("old-continuation-hash"))
    val restored = GitHubAutoReplyRefreshJob.Factory().create(originalJob.parameters, originalJob.serialize()).apply {
      setContext(RuntimeEnvironment.getApplication())
    }
    assertTrue(restored.run().isSuccess)
    assertEquals(listOf(replyId, continuationId), sentMessages.map { it.messageToEdit })
    assertTrue(sentMessages.last().body.startsWith("No additional group members"))
    assertTrue(sentMessages.all { it.mentions.isEmpty() })
  }

  @Test
  fun `screening blocks directory commands aliases and category requests only for this applicant in this room`() {
    val jobs = directoryCommands()
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(applicant, peer)
    val other = recipients.createGroup(applicant)
    val review = startScreening(room.groupId, applicant)
    val commands = listOf("!groups", "!group", "!links 1", "!groups 1")
    commands.forEachIndexed { index, command -> runJob(insertRequest(applicant, room.groupId, command, 1000L + index)) }
    verify(exactly = 0) { GitHubAutoReply.getCachedReplyFor(any(), any()) }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())

    runJob(insertRequest(applicant, other.groupId, "!groups", 1010))
    runJob(insertRequest(applicant, body = "!groups", timestamp = 1011))
    runJob(insertRequest(applicant, room.groupId, "!other", 1012))
    assertEquals(listOf(other.recipientId, applicant, room.recipientId), sentMessages.map { it.threadRecipient.id })

    // Both public slots remain available to peers. Even after they run out, no DM or reaction goes to the applicant.
    sentMessages.clear()
    runJob(insertRequest(peer, room.groupId, "!groups", 1020))
    runJob(insertRequest(peer, room.groupId, "!group 1", 1021))
    val store = GatewayStore(gatewayDb)
    assertTrue(store.save(review, review.transition(GatewayPhase.WAITING_FOR_DECISION)))
    val blocked = insertRequest(applicant, room.groupId, "!groups 1", 1022)
    runJob(blocked)
    assertEquals(listOf(room.recipientId, room.recipientId), sentMessages.map { it.threadRecipient.id })
    assertTrue(SignalDatabase.reactions.getReactions(MessageId(blocked)).isEmpty())
    assertTrue(jobs.none { it is ReactionSendJob || it is GitHubAutoReplyRefreshJob })

    assertTrue(store.finish(store.request(review.id)!!, "approved"))
    runJob(insertRequest(applicant, room.groupId, "!groups 1", 1023))
    assertEquals(applicant, sentMessages.last().threadRecipient.id)
  }

  @Test
  fun `screening that starts during a directory fetch prevents the reply even with cooldown disabled`() {
    directoryCommands(defaults = "<groupreplycooldownminutes>0</groupreplycooldownminutes>")
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns null
    every { GitHubAutoReply.getReplyFor(any(), any()) } answers {
      startScreening(room.groupId, applicant)
      reply
    }
    runJob(insertRequest(applicant, room.groupId))
    verify(exactly = 1) { GitHubAutoReply.getReplyFor(any(), "!groups") }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `screening stops queued directory refreshes for public replies and private fallback replies`() {
    val jobs = directoryCommands(refresh = true)
    val applicant = recipients.createRecipient("Applicant")
    val room = recipients.createGroup(applicant)
    repeat(3) { runJob(insertRequest(applicant, room.groupId, "!group 1", 1000L + it)) }
    assertEquals(listOf(room.recipientId, room.recipientId, applicant), sentMessages.map { it.threadRecipient.id })
    sentMessages.forEach {
      SignalDatabase.messages.markAsSent(SignalDatabase.messages.getMessageFor(it.sentTimeMillis, Recipient.self().id)!!.id)
    }
    startScreening(room.groupId, applicant)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply.copy(text = "Updated directory")
    sentMessages.clear()
    val refreshes = jobs.filterIsInstance<GitHubAutoReplyRefreshJob>()
    assertEquals(3, refreshes.size)
    refreshes.forEach { job ->
      job.setContext(RuntimeEnvironment.getApplication())
      assertTrue(job.run().isSuccess)
    }
    verify(exactly = 0) { GitHubAutoReply.getReplyFor(any(), any()) }
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `transport checks the originating room of queued public and private directory replies and edits`() {
    val jobs = directoryCommands(refresh = true)
    val context = RuntimeEnvironment.getApplication()
    val applicant = recipients.createRecipient("Applicant")
    val peer = recipients.createRecipient("Peer")
    val room = recipients.createGroup(applicant, peer)
    val other = recipients.createGroup(applicant)
    fun queue(sender: RecipientId, group: GroupId, command: String): OutgoingMessage {
      val index = sentMessages.size
      runJob(insertRequest(sender, group, command, 1000L + index))
      return sentMessages[index]
    }
    fun allowed(message: OutgoingMessage) = GatewayRuntime.maySend(context, message.sentTimeMillis, message.threadRecipient.id.toLong())

    val public = queue(applicant, room.groupId, "!groups")
    val peerReply = queue(peer, room.groupId, "!groups")
    val dm = queue(applicant, room.groupId, "!group 1")
    val original = SignalDatabase.messages.getMessageFor(dm.sentTimeMillis, Recipient.self().id)!!
    SignalDatabase.messages.markAsSent(original.id)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply.copy(text = "Updated directory")
    val refresh = jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().last()
    refresh.setContext(context)
    assertTrue(refresh.run().isSuccess)
    val edit = sentMessages.last()
    assertEquals(original.id, edit.messageToEdit)
    val privateReply = queue(applicant, room.groupId, "!groups")
    val otherRoom = queue(applicant, other.groupId, "!groups")
    val otherCommand = queue(applicant, room.groupId, "!other")
    assertTrue(listOf(public, edit, privateReply).all(::allowed))
    startScreening(room.groupId, applicant)
    assertFalse(allowed(public))
    assertFalse(allowed(edit))
    assertFalse(allowed(privateReply))
    assertTrue(allowed(peerReply))
    assertTrue(allowed(otherRoom))
    assertTrue(allowed(otherCommand))
  }

  @Test
  fun `directory aliases share two public replies then send privately and react once to each command`() {
    val jobs = directoryCommands()
    val sender = recipients.createRecipient("Unknown sender", profileSharing = false)
    val group = recipients.createGroup(sender)
    val requests = listOf("!groups", "!group 1", "!links", "!groups 1").mapIndexed { index, body ->
      insertRequest(sender, group.groupId, body, 1000L + index).also(::runJob)
    }
    assertEquals(listOf(group.recipientId, group.recipientId, sender, sender), sentMessages.map { it.threadRecipient.id })
    assertTrue(sentMessages.all { it.body == "Group Chats" && it.outgoingQuote == null })
    requests.take(2).forEach { assertTrue(SignalDatabase.reactions.getReactions(MessageId(it)).isEmpty()) }
    requests.drop(2).forEach {
      val reaction = SignalDatabase.reactions.getReactions(MessageId(it)).single()
      assertEquals(Recipient.self().id, reaction.author)
      assertEquals("📩", reaction.emoji)
    }
    val dm = sentMessages[2]
    assertTrue(org.thoughtcrime.securesms.gateway.GatewayRuntime.preservesContact(RuntimeEnvironment.getApplication(), sender.toLong(), dm.sentTimeMillis))
    assertFalse(Recipient.resolved(sender).fresh().isProfileSharing)
    assertFalse(Recipient.resolved(sender).fresh().isSystemContact)
    assertFalse(Recipient.resolved(sender).fresh().isHidden)
    assertFalse(GitHubAutoReplyJob.canReply(Recipient.resolved(sender), SignalDatabase.messages.getMessageFor(dm.sentTimeMillis, Recipient.self().id)!!.threadId))
    // Confirmed sends lose their pending metadata; rerunning still recovers the same messages.
    sentMessages.toList().forEach {
      val native = SignalDatabase.messages.getMessageFor(it.sentTimeMillis, Recipient.self().id)!!
      SignalDatabase.messages.markAsSent(native.id)
      org.thoughtcrime.securesms.gateway.GatewayRuntime.sent(RuntimeEnvironment.getApplication(), it.threadRecipient.id.toLong(), it.sentTimeMillis, native.id)
    }
    runJob(requests.last())
    assertEquals(4, sentMessages.size)
    assertEquals(2, jobs.filterIsInstance<ReactionSendJob>().size)
    assertFalse(Recipient.resolved(sender).fresh().isProfileSharing)
  }

  @Test
  fun `directory allowance is shared by senders without affecting other rooms commands or direct chats`() {
    directoryCommands()
    val alice = recipients.createRecipient("Alice", profileSharing = false)
    val bob = recipients.createRecipient("Bob")
    val charlie = recipients.createRecipient("Charlie", profileSharing = false)
    val first = recipients.createGroup(alice, bob, charlie)
    val second = recipients.createGroup(alice)
    runJob(insertRequest(alice, first.groupId, "!groups", 1000))
    runJob(insertRequest(bob, first.groupId, "!group 1", 1001))
    val privateRequest = insertRequest(charlie, first.groupId, "!links", 1002)
    runJob(privateRequest)
    assertEquals(listOf(first.recipientId, first.recipientId, charlie), sentMessages.map { it.threadRecipient.id })
    assertEquals("📩", SignalDatabase.reactions.getReactions(MessageId(privateRequest)).single().emoji)
    assertTrue(org.thoughtcrime.securesms.gateway.GatewayRuntime.preservesContact(RuntimeEnvironment.getApplication(), charlie.toLong(), sentMessages[2].sentTimeMillis))
    assertFalse(Recipient.resolved(charlie).fresh().isProfileSharing)
    assertFalse(Recipient.resolved(charlie).fresh().isSystemContact)
    runJob(insertRequest(alice, second.groupId, "!group", 2001))
    runJob(insertRequest(charlie, first.groupId, "!other", 2002))
    runJob(insertRequest(bob, body = "!groups", timestamp = 2003))
    assertEquals(listOf(second.recipientId, first.recipientId, bob), sentMessages.takeLast(3).map { it.threadRecipient.id })
  }

  @Test
  fun `global XML directory cooldown applies to every group`() {
    directoryCommands(defaults = "<groupreplycooldownminutes>10</groupreplycooldownminutes>")
    val alice = recipients.createRecipient("Alice", profileSharing = false)
    val bob = recipients.createRecipient("Bob", profileSharing = false)
    val charlie = recipients.createRecipient("Charlie", profileSharing = false)
    val groups = listOf(recipients.createGroup(alice, bob, charlie), recipients.createGroup(alice, bob, charlie))
    val store = org.thoughtcrime.securesms.gateway.GatewayStore(gatewayDb)
    val sixMinutesAgo = System.currentTimeMillis() - 360_000L
    var invocation = Long.MAX_VALUE
    var timestamp = sixMinutesAgo
    groups.forEach { group ->
      listOf(alice, bob).forEach { sender ->
        assertFalse(requireNotNull(store.reserveGroupReply(group.groupId.toString(), Recipient.resolved(sender).requireAci().toString(), invocation--, sixMinutesAgo, 600_000L) { ++timestamp }).privately)
      }
      val commandId = insertRequest(charlie, group.groupId, "!groups")
      runJob(commandId)
      assertEquals(charlie, sentMessages.last().threadRecipient.id)
      assertEquals("📩", SignalDatabase.reactions.getReactions(MessageId(commandId)).single().emoji)
    }
    assertEquals(2, sentMessages.size)
  }

  @Test
  fun `zero global XML directory cooldown keeps all responses public`() {
    val jobs = directoryCommands(defaults = "<groupreplycooldownminutes>0</groupreplycooldownminutes>")
    val alice = recipients.createRecipient("Alice", profileSharing = false)
    val bob = recipients.createRecipient("Bob", profileSharing = false)
    val group = recipients.createGroup(alice, bob)
    listOf(alice, bob, alice, bob).forEachIndexed { index, sender ->
      runJob(insertRequest(sender, group.groupId, "!groups", 1000L + index))
    }
    assertEquals(4, sentMessages.size)
    assertTrue(sentMessages.all { it.threadRecipient.id == group.recipientId && it.body == "Group Chats" })
    assertTrue(jobs.none { it is ReactionSendJob })
  }

  @Test
  fun `private directory refresh edits only the DM after serialization without accepting the sender`() {
    val jobs = directoryCommands(refresh = true)
    val sender = recipients.createRecipient("Unknown sender", profileSharing = false)
    val group = recipients.createGroup(sender)
    repeat(3) { runJob(insertRequest(sender, group.groupId, "!groups", 1000L + it)) }
    val privateMessage = sentMessages[2]
    val original = SignalDatabase.messages.getMessageFor(privateMessage.sentTimeMillis, Recipient.self().id)!!
    SignalDatabase.messages.markAsSent(original.id)
    every { GitHubAutoReply.getReplyFor(any(), any()) } returns reply.copy(text = "Updated directory")
    val queued = jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().last()
    val restored = GitHubAutoReplyRefreshJob.Factory().create(queued.parameters, queued.serialize()).apply { setContext(RuntimeEnvironment.getApplication()) }
    sentMessages.clear()
    assertTrue(restored.run().isSuccess)
    val edit = sentMessages.single()
    assertEquals(sender, edit.threadRecipient.id)
    assertEquals(original.id, edit.messageToEdit)
    assertEquals("Updated directory", edit.body)
    assertTrue(org.thoughtcrime.securesms.gateway.GatewayRuntime.preservesContact(RuntimeEnvironment.getApplication(), sender.toLong(), edit.sentTimeMillis))
    assertFalse(Recipient.resolved(sender).fresh().isProfileSharing)
  }

  @Test
  fun `private directory refresh stops if its recipient becomes blocked`() {
    val jobs = directoryCommands(refresh = true)
    val sender = recipients.createRecipient("Unknown sender", profileSharing = false)
    val group = recipients.createGroup(sender)
    repeat(3) { runJob(insertRequest(sender, group.groupId, "!groups", 1000L + it)) }
    val native = SignalDatabase.messages.getMessageFor(sentMessages[2].sentTimeMillis, Recipient.self().id)!!
    SignalDatabase.messages.markAsSent(native.id)
    SignalDatabase.recipients.setBlocked(sender, true, System.currentTimeMillis())
    Recipient.live(sender).refresh()
    sentMessages.clear()
    val job = jobs.filterIsInstance<GitHubAutoReplyRefreshJob>().last().apply { setContext(RuntimeEnvironment.getApplication()) }
    assertTrue(job.run().isSuccess)
    assertTrue(sentMessages.isEmpty())
  }

  @Test
  fun `reserved scans keep their admin audience even when the XML contains a directory`() {
    directoryCommands()
    val context = RuntimeEnvironment.getApplication()
    val document = GitHubAutoReply.configurationDocument(context)!!
    val triggers = document.document.getElementsByTagName("triggers").item(0)
    triggers.appendChild(document.document.createElement("trigger").apply { textContent = "!scan" })
    val xml = document.toXml()
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } returns org.thoughtcrime.securesms.github.CommandsSnapshot(xml, xml, null)
    val admin = recipients.createRecipient("Admin")
    val group = recipients.createGroup(admin)
    runJob(insertRequest(admin, group.groupId, "!scan", 1000))
    val message = SignalDatabase.messages.getMessageFor(sentMessages.single().sentTimeMillis, Recipient.self().id)!!
    assertTrue(org.thoughtcrime.securesms.gateway.GatewayAudience.metadata(context, message.id).isNotEmpty())
    runJob(insertRequest(admin, group.groupId, "!groups", 1001))
    runJob(insertRequest(admin, group.groupId, "!group 1", 1002))
    assertEquals(3, sentMessages.size)
    assertTrue(sentMessages.all { it.threadRecipient.id == group.recipientId })
  }

  private fun startScreening(room: GroupId, applicant: RecipientId): GatewayRequest {
    val store = GatewayStore(gatewayDb)
    val source = GatewayGroup("source", "Source", true, enabled = true, destination = room.toString())
    val request = store.intake(source, Recipient.resolved(applicant).requireAci().toString(), 1, GatewayDefaults(), 100)
    assertTrue(store.save(request, request.transition(GatewayPhase.WAITING_FOR_RESPONSE)))
    return store.request(request.id)!!
  }

  private fun directoryCommands(refresh: Boolean = false, defaults: String = ""): MutableList<Job> {
    val context = RuntimeEnvironment.getApplication()
    context.getDatabasePath(org.thoughtcrime.securesms.gateway.GatewayDatabase.NAME).apply { parentFile!!.mkdirs(); createNewFile() }
    val xml = """<commands><gateway><defaults>$defaults</defaults></gateway>
      <command><triggers><trigger>!groups</trigger><trigger>!group</trigger><trigger>!links</trigger></triggers>
      <response><groups view="categories"><category name="Tech"><group><groupid>0</groupid><description>Example</description><link>https://signal.group/#example</link></group></category></groups></response></command>
      <command><triggers><trigger>!other</trigger></triggers><response><text>Other</text></response></command></commands>"""
    every { GitHubAutoReply.configurationDocument(any(), any()) } returns CommandDocument.parse(xml)
    every { GitHubAutoReply.configurationSnapshot(any(), any()) } returns org.thoughtcrime.securesms.github.CommandsSnapshot(xml, xml, null)
    every { GitHubAutoReply.getCachedReplyFor(any(), any()) } returns reply
    every { GitHubAutoReply.needsRefresh(any()) } returns refresh
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } answers {
      SignalDatabase.messages.insertMessageOutbox(secondArg(), thirdArg())
      thirdArg<Long>()
    }
    val jobs = mutableListOf<Job>()
    justRun { AppDependencies.jobManager.add(capture(jobs)) }
    return jobs
  }

  private fun demote(group: TestGroupInfo, member: RecipientId) {
    val current = SignalDatabase.groups.getGroup(group.groupId).get().requireV2GroupProperties().decryptedGroup
    val aci = Recipient.resolved(member).requireAci().toByteString()
    SignalDatabase.groups.update(
      group.groupId,
      current.copy(members = current.members.map { if (it.aciBytes == aci) it.copy(role = Member.Role.DEFAULT) else it }),
      null
    )
  }

  private fun scanRefreshJob(requestId: Long, replyId: Long, initial: CommandReply) = GitHubAutoReplyRefreshJob(requestId, replyId, initial.contentHash()).apply {
    setContext(RuntimeEnvironment.getApplication())
  }

  private fun refreshJob(requestId: Long, replyId: Long) = GitHubAutoReplyRefreshJob(requestId, replyId, reply.contentHash()).apply {
    setContext(RuntimeEnvironment.getApplication())
  }

  private fun insertRequest(sender: RecipientId, groupId: GroupId? = null, body: String = "!groups", timestamp: Long = 100L): Long {
    return SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(
        type = MessageType.NORMAL,
        from = sender,
        sentTimeMillis = timestamp,
        serverTimeMillis = timestamp,
        receivedTimeMillis = 200L,
        groupId = groupId,
        body = body,
        isUnidentified = true
      )
    ).get().messageId
  }

  private fun runJob(requestId: Long) {
    val result = GitHubAutoReplyJob(requestId).apply {
      setContext(RuntimeEnvironment.getApplication())
    }.run()
    assertTrue("Reply job should complete successfully: $result", result.isSuccess)
  }
}
