/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.moderation

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkStatic
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.ServiceId.PNI
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedBannedMember
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCache
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.commands.CommandHelp
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.jobmanager.lifespanMillis
import org.thoughtcrime.securesms.jobs.AdminDeleteSendJob
import org.thoughtcrime.securesms.jobs.protos.AdminDeleteJobData
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.GroupTestingUtils.TestGroupInfo
import org.thoughtcrime.securesms.util.MessageConstraintsUtil
import java.util.UUID
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class CleanupIntegrationTest : AssistantIntegrationTest() {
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
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup")))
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
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup", 101)))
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
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup")))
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
    assertTrue(CommandController.handle(context, command))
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
    fun cleanup(id: Long, at: Long) = CommandController.handle(context, incoming(admin, group.groupId, "!cleanup", at, quote = quoteFor(id)))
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
    fun invoke(id: Long) = assertTrue(CommandController.handle(context, id))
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
    assertTrue(CommandController.handle(context, command))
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
    fun invoke(id: Long) = assertTrue(CommandController.handle(context, id))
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
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).memberLevel(Recipient.resolved(member)).isInGroup)
    fun command(time: Long) = incoming(admin, group.groupId, "!cleanup \uFFFC", time, mentions = listOf(Mention(member, 9, 1)))
    val cancelled = command(101)
    beforeCommit = { SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(cancelled), admin) }
    assertTrue(CommandController.handle(context, cancelled))
    beforeCommit = { demote(group, admin) }
    assertTrue(CommandController.handle(context, command(102)))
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
    assertFalse("group-cleanup" in CommandHelp.adminReferenceScopes(document))
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup")))
    xml = enabled.replace("<paused>0</paused>", "<paused>1</paused>")
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup", 101)))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    xml = enabled
    assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!cleanup", 102)))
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
    assertTrue(CommandController.handle(context, command))
    verify(exactly = 1) { BlocklistCache.shared.refresh() }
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
    repeat(2) { assertTrue(CommandController.handle(context, incoming(admin, group.groupId, "!blocklist cleanup", now + it))) }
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
    CommandController.handle(context, incoming(member, group.groupId, body, 11))
    CommandController.handle(context, incoming(admin, null, body, 12))
    CommandController.handle(context, incoming(admin, group.groupId, body, 13, quote = quoted))
    CommandController.handle(context, incoming(admin, group.groupId, "$body @name", 14))
    val enabled = xml
    listOf("!blocklist", "!cleanup").forEachIndexed { index, trigger ->
      val document = CommandDocument.parse(enabled)
      document.setCommandsActive(trigger, false)
      xml = document.toXml()
      assertFalse("group-blocklist-cleanup" in CommandHelp.adminReferenceScopes(document))
      CommandController.handle(context, incoming(admin, group.groupId, body, 15L + index))
    }
    xml = enabled.replace("<paused>0</paused>", "<paused>1</paused>")
    CommandController.handle(context, incoming(admin, group.groupId, body, 17))
    xml = enabled
    configureSource(group)
    update(group.groupId.toString(), "throttle", "1")
    CommandController.handle(context, incoming(admin, group.groupId, body, 18))
    assertTrue(sent.isEmpty())
    xml = enabled
    demote(group, recipients.self)
    CommandController.handle(context, incoming(admin, group.groupId, body, 19))
    assertTrue(sent.single().body.contains("admin rights"))
    verify(exactly = 0) { BlocklistCache.shared.refresh() }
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
    fun invoke(time: Long) = CommandController.handle(context, incoming(admin, group.groupId, "!blocklist cleanup", time))
    every { BlocklistCache.shared.refresh() } returns null
    assertTrue(invoke(now))
    assertTrue(sent.single().body.contains("Could not refresh"))
    verify(exactly = 0) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    every { BlocklistCache.shared.refresh() } answers { cachedBlocklist = onlineBlocklist; onlineBlocklist }
    assertTrue(invoke(now + 1))
    beforeCommit = { demote(group, admin) }
    assertTrue(invoke(now + 2))
    verify(exactly = 2) { GatewayGroupActions.applyAdminCleanup(any(), any(), any(), any(), any(), any()) }
    assertTrue(SignalDatabase.groups.requireGroup(group.groupId).memberLevel(Recipient.resolved(target)).isInGroup)
    assertFalse(SignalDatabase.messages.getMessageRecord(post).isRemoteDelete)
    assertTrue(jobs.none { it is AdminDeleteSendJob })
  }

  private fun setBans(group: TestGroupInfo, bans: Set<ServiceId>) {
    val state = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(group.groupId, state.copy(bannedMembers = bans.map { DecryptedBannedMember(serviceIdBytes = it.toByteString(), timestamp = 1) }), null)
  }

  private fun mockCleanup(group: TestGroupInfo, beforeCommit: () -> Unit = {}) {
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
}
