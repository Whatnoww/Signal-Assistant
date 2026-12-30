/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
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
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.gateway.GatewayAudience
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.GatewayStore
import org.thoughtcrime.securesms.assistant.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.groups.BlocklistGroupActions
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.messages.DataMessageProcessor
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.util.toDataMessage

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class BlocklistCommandsIntegrationTest : AssistantIntegrationTest() {
  @Test fun `blocklist admins in an unrelated group can add admins and regular members and get private confirmation`() {
    val admin = recipients.createRecipient("Reporting admin", profileSharing = false)
    val target = recipients.createRecipient("New admin")
    val other = recipients.createRecipient("New member")
    val source = recipients.createGroup(admin, target, other)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, any(), any()) } answers {
      arg<Runnable>(5).run()
      val member = arg<Recipient>(2)
      val role = if (arg<Boolean>(4)) Member.Role.ADMINISTRATOR else Member.Role.DEFAULT
      val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
      SignalDatabase.groups.update(report.groupId, current.copy(members = current.members + DecryptedMember(aciBytes = member.requireAci().toByteString(), role = role)), null)
    }

    val request = blocklistInput(admin, source.groupId, target, admin = true)
    assertTrue(CommandController.handle(context, request))
    assertTrue(sent.single().body.contains("No spam report"))
    verify(exactly = 0) { BlocklistCache.shared.refresh() }
    assertTrue(SignalDatabase.groups.requireGroup(report.groupId).isAdmin(Recipient.resolved(target)))
    assertTrue(CommandController.handle(context, blocklistInput(admin, source.groupId, other, timestamp = 101)))
    assertTrue(sent.last().body.contains("Added as a member"))
    assertTrue(sent.last().body.contains("Not on the ACI-Blocklist before this request"))
    assertFalse(SignalDatabase.groups.requireGroup(report.groupId).isAdmin(Recipient.resolved(other)))
    assertTrue(sent.all { it.threadRecipient.id == admin })
    assertFalse(Recipient.resolved(admin).fresh().isProfileSharing)
    CommandController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 102))
    verify(exactly = 2) { BlocklistGroupActions.apply(any(), report.groupId, any(), any(), any(), any()) }
  }

  @Test fun `a blocklist group ban does not stop adding a listed member or inviting an unlisted account`() {
    val admin = recipients.createRecipient("Admin")
    val listed = recipients.createRecipient("Listed")
    val unlisted = recipients.createRecipient("Unlisted")
    val other = recipients.createRecipient("Other")
    val source = recipients.createGroup(admin, listed, unlisted)
    val report = recipients.createGroup(admin)
    val bans = listOf(listed, unlisted, other).map {
      DecryptedBannedMember(serviceIdBytes = Recipient.resolved(it).requireAci().toByteString(), timestamp = 1)
    }
    fun state() = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
    SignalDatabase.groups.update(report.groupId, state().copy(bannedMembers = bans), null)
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    onlineBlocklist = setOf(Recipient.resolved(listed).requireAci().toString())
    cachedBlocklist = setOf(Recipient.resolved(unlisted).requireAci().toString())
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) } answers {
      arg<Runnable>(5).run()
      val target = arg<Recipient>(2)
      val bytes = target.requireAci().toByteString()
      val current = state()
      assertTrue(current.bannedMembers.any { it.serviceIdBytes == bytes })
      val updated = current.copy(bannedMembers = current.bannedMembers.filterNot { it.serviceIdBytes == bytes })
      val result = if (target.id == listed) {
        updated.copy(members = updated.members + DecryptedMember(aciBytes = bytes, role = Member.Role.DEFAULT))
      } else {
        updated.copy(pendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = bytes)))
      }
      SignalDatabase.groups.update(report.groupId, result, null)
    }
    CommandController.handle(context, blocklistInput(admin, source.groupId, listed))
    CommandController.handle(context, blocklistInput(admin, source.groupId, unlisted, timestamp = 101))
    assertEquals(2, sent.size)
    assertTrue(sent.first().body.contains("Already on the ACI-Blocklist"))
    assertTrue(sent.first().body.contains("Added as a member"))
    assertTrue(sent.last().body.contains("Not on the ACI-Blocklist before this request"))
    assertTrue(sent.last().body.contains("without waiting for acceptance"))
    assertTrue(sent.all { it.threadRecipient.id == admin && !it.body.contains("banned") })
    assertEquals(listOf(bans.last()), state().bannedMembers)
    verify(exactly = 2) { BlocklistCache.shared.refresh() }
  }

  @Test fun `failed and unchanged group adds and an existing invitation still report when the list check fails`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val source = recipients.createGroup(admin, target)
    val report = recipients.createGroup(admin)
    val current = SignalDatabase.groups.requireGroup(report.groupId).requireV2GroupProperties().decryptedGroup
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    every { BlocklistCache.shared.refresh() } returns null
    mockkObject(BlocklistGroupActions)
    var attempts = 0
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), BlocklistGroupActions.Action.ADD, false, any()) } answers {
      arg<Runnable>(5).run()
      if (++attempts == 1) throw java.io.IOException("Group add failed")
    }
    mockkObject(BlocklistReports)
    try {
      justRun { BlocklistReports.enqueueCommand(any(), any(), any(), any()) }
      CommandController.handle(context, blocklistInput(admin, source.groupId, target))
      verify(exactly = 1) { BlocklistReports.enqueueCommand(context, report.groupId, aci, false) }
      CommandController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 101))
      verify(exactly = 2) { BlocklistReports.enqueueCommand(context, report.groupId, aci, false) }
      SignalDatabase.groups.update(report.groupId, current.copy(pendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString()))), null)
      CommandController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 102))
      verify(exactly = 1) { BlocklistReports.enqueueCommand(context, report.groupId, aci, true) }
      assertEquals(2, attempts)
      assertEquals(3, sent.size)
      assertTrue(sent.all { it.body.contains("Could not check the ACI-Blocklist") && it.body.contains("Report queued") })
    } finally {
      unmockkObject(BlocklistReports)
    }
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
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ADDED
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    val change = DecryptedGroupChange(revision = 42, newMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    BlocklistReports.report(context, report.groupId, change, AciReportingGroups("", report.groupId.toString()), aci)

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
    val groups = AciReportingGroups("", report.groupId.toString())
    val member = DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)
    val admission = DecryptedGroupChange(newMembers = listOf(member))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.FAILED
    BlocklistReports.report(context, report.groupId, admission, groups, aci)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ADDED
    BlocklistReports.report(context, report.groupId, admission, groups)
    BlocklistReports.report(context, report.groupId, admission.copy(newMembers = listOf(member.copy(role = Member.Role.ADMINISTRATOR))), groups, aci)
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
    every { GitHubBlocklistUpdater.appendAci(any()) } returns GitHubBlocklistUpdater.Result.ADDED
    val change = DecryptedGroupChange(
      newMembers = listOf(DecryptedMember(aciBytes = Recipient.resolved(other).requireAci().toByteString())),
      promoteRequestingMembers = listOf(DecryptedApproveMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT))
    )
    BlocklistReports.report(context, report.groupId, change, AciReportingGroups("", report.groupId.toString()), aci)
    verify(exactly = 2) { GitHubBlocklistUpdater.appendAci(any()) }
    val warning = sent.single { it.threadRecipient.id == shared.recipientId }
    assertEquals(target, warning.mentions.single().recipientId)
    assertEquals(setOf(other), GatewayAudience.targets(context, audienceOf(warning), warning.threadRecipient))
  }

  @Test fun `a command invitation reports immediately and acceptance after restart repeats nothing`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(admin)
    val shared = recipients.createGroup(target, admin)
    val groups = AciReportingGroups("", report.groupId.toString())
    val invite = DecryptedGroupChange(newPendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val join = DecryptedGroupChange(promotePendingMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ADDED
    BlocklistReports.report(context, report.groupId, invite, groups, aci)
    assertEquals("Member $aci", sent.single { it.threadRecipient.id == report.recipientId }.body)
    val alert = sent.single { it.threadRecipient.id == shared.recipientId }
    assertEquals(setOf(admin), GatewayAudience.targets(context, audienceOf(alert), alert.threadRecipient))
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }

    every { GatewayDatabase.get(any()) } returns GatewayStore(db)
    BlocklistReports.report(context, report.groupId, join.copy(revision = 2), groups)
    assertEquals(2, sent.size)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
    assertNull(store.takeBlocklistInvite(report.groupId.toString(), aci.toString()))
  }

  @Test fun `cancelling a command invitation leaves a later manual invite independent`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(admin)
    val shared = recipients.createGroup(target, admin)
    val groups = AciReportingGroups("", report.groupId.toString())
    val invite = DecryptedGroupChange(newPendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val cancel = DecryptedGroupChange(deletePendingMembers = listOf(DecryptedPendingMemberRemoval(serviceIdBytes = aci.toByteString())))
    val join = DecryptedGroupChange(promotePendingMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ALREADY_LISTED
    BlocklistReports.report(context, report.groupId, invite, groups, aci)
    assertEquals("Member $aci", sent.single().body)
    BlocklistReports.report(context, report.groupId, cancel, groups)
    BlocklistReports.report(context, report.groupId, invite, groups)
    assertEquals(1, sent.size)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ADDED
    BlocklistReports.report(context, report.groupId, join, groups)
    assertEquals(2, sent.count { it.threadRecipient.id == report.recipientId })
    assertTrue(sent.none { it.threadRecipient.id == shared.recipientId })
  }

  @Test fun `acceptance retries a failed list update without reposting the ACI`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(admin)
    val shared = recipients.createGroup(target, admin)
    val groups = AciReportingGroups("", report.groupId.toString())
    val invite = DecryptedGroupChange(newPendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val join = DecryptedGroupChange(promotePendingMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returnsMany listOf(GitHubBlocklistUpdater.Result.FAILED, GitHubBlocklistUpdater.Result.ADDED)
    BlocklistReports.report(context, report.groupId, invite, groups, aci)
    assertEquals("Member $aci", sent.single().body)
    BlocklistReports.report(context, report.groupId, join, groups)
    assertEquals(1, sent.count { it.threadRecipient.id == report.recipientId })
    assertEquals(1, sent.count { it.threadRecipient.id == shared.recipientId })
    verify(exactly = 2) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
  }

  @Test fun `acceptance retries only a failed announcement for an already listed invitee`() {
    val target = recipients.createRecipient("Member")
    val aci = Recipient.resolved(target).requireAci()
    val report = recipients.createGroup(recipients.createRecipient("Admin"))
    val groups = AciReportingGroups("", report.groupId.toString())
    val invite = DecryptedGroupChange(newPendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val join = DecryptedGroupChange(promotePendingMembers = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT)))
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(aci.toString()) } returns GitHubBlocklistUpdater.Result.ALREADY_LISTED
    val announcements = mutableListOf<OutgoingMessage>()
    every { MessageSender.send(any(), capture(announcements), any(), any(), any(), any()) } returnsMany listOf(-1L, 1L)

    BlocklistReports.report(context, report.groupId, invite, groups, aci)
    assertEquals("Member $aci", announcements.single().body)
    BlocklistReports.report(context, report.groupId, join, groups)
    assertEquals(2, announcements.size)
    assertEquals("Member $aci", announcements.last().body)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
    verify(exactly = 0) { MessageSender.sendAssistantGroupReply(any(), any(), any(), any()) }
  }

  @Test fun `only a reporting admin can add the quoted author as a regular blocklist member`() {
    val admin = recipients.createRecipient("Reporting admin")
    val local = recipients.createRecipient("Local admin")
    val target = recipients.createRecipient("Unknown")
    val source = recipients.createGroup(admin, local, target)
    demote(source, admin)
    val report = recipients.createGroup(admin)
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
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
    CommandController.handle(context, incoming(local, source.groupId, "!blocklist add", 102, quote = quoted))
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add admin", 103, quote = quoted))
    CommandController.handle(context, incoming(admin, null, "!blocklist add", 104, quote = quoted))
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add", 105, quote = quoted))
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
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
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
    CommandController.handle(context, blocklistInput(admin, source.groupId, former, timestamp = 102))
    CommandController.handle(context, blocklistInput(admin, source.groupId, former, admin = true, timestamp = 103))
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add", 104, quote = elsewhere))
    val missing = QuoteModel(1234, former, "Missing", QuoteMissingState.Original, null, null, QuoteModel.Type.NORMAL, null)
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add", 105, quote = missing))
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add", 106, quote = quote))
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
    CommandController.handle(context, blocklistInput(admin, source.groupId, target))
    every { BlocklistReports.groups.blocklistGroup } returns GroupId.v2orThrow(ByteArray(32) { 4 }).toString()
    CommandController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 101))
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    CommandController.handle(context, blocklistInput(admin, null, target, timestamp = 102))
    assertTrue(sent.isEmpty())
    CommandController.handle(context, incoming(admin, source.groupId, "!blocklist add admin @Target", 103))
    assertTrue(sent.single().body.contains("Signal mention"))
    val active = xml
    val document = CommandDocument.parse(xml)
    document.setCommandsActive("!blocklist", false)
    xml = document.toXml()
    CommandController.handle(context, blocklistInput(admin, source.groupId, target, admin = true, timestamp = 104))
    xml = active
    demote(report, admin)
    CommandController.handle(context, blocklistInput(admin, source.groupId, target, timestamp = 105))
    assertEquals(1, sent.size)
    verify(exactly = 0) { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) }
  }

  @Test fun `blocklist command checks the reporting admin again under the membership lock`() {
    val admin = recipients.createRecipient("Admin")
    val target = recipients.createRecipient("Target")
    val source = recipients.createGroup(admin, target)
    val report = recipients.createGroup(admin)
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    var changed = false
    every { BlocklistGroupActions.apply(any(), report.groupId, any(), any(), true, any()) } answers {
      val guard = arg<Runnable>(5)
      guard.run()
      demote(report, admin)
      guard.run()
      changed = true
    }
    CommandController.handle(context, blocklistInput(admin, source.groupId, target, admin = true))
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
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    mockkObject(BlocklistGroupActions)
    every { BlocklistGroupActions.apply(any(), any(), any(), any(), any(), any()) } answers { arg<Runnable>(5).run() }
    CommandController.handle(context, blocklistInput(admin, report.groupId, member, admin = true))
    CommandController.handle(context, blocklistInput(admin, source.groupId, applicant, admin = true, timestamp = 101))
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
    every { BlocklistReports.groups.blocklistGroup } returns report.groupId.toString()
    CommandController.handle(context, incoming(other, source.groupId, "!help"))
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

  private fun blocklistInput(sender: RecipientId, group: GroupId?, target: RecipientId, admin: Boolean = false, timestamp: Long = 100): Long {
    val prefix = if (admin) "!blocklist add admin " else "!blocklist add "
    return incoming(sender, group, "${prefix}\uFFFC", timestamp, mentions = listOf(Mention(target, prefix.length, 1)))
  }
}
