/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId.ACI
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.signal.storageservice.storage.protos.groups.local.DecryptedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedPendingMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.thoughtcrime.securesms.assistant.github.GitHubBlocklistUpdater
import org.thoughtcrime.securesms.assistant.github.blocklistEntries
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.whispersystems.signalservice.api.groupsv2.GroupChangeReconstruct

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AciBlocklistReportingTest {

  @get:Rule
  val recipients = RecipientTestRule()

  private val reportingGroup = GroupId.v2orThrow(ByteArray(32) { 1 })
  private val adminGroup = GroupId.v2orThrow(ByteArray(32) { 2 })
  private val otherGroup = GroupId.v2orThrow(ByteArray(32) { 3 })
  private var reportingGroups = AciReportingGroups(announcementGroup = adminGroup.toString(), blocklistGroup = reportingGroup.toString())
  private val sentMessages = mutableListOf<OutgoingMessage>()
  private lateinit var aci: ACI

  @Before
  fun setUp() {
    aci = Recipient.resolved(recipients.createRecipient("Reported Account")).requireAci()
    mockkStatic(MessageSender::class)
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } returns 1L
    mockkObject(GitHubBlocklistUpdater)
    every { GitHubBlocklistUpdater.appendAci(any()) } returns GitHubBlocklistUpdater.Result.ADDED
    mockkObject(BlocklistCache.shared)
    every { BlocklistCache.shared.get() } returns emptySet()
  }

  @After
  fun tearDown() {
    unmockkObject(BlocklistCache.shared, GitHubBlocklistUpdater)
    unmockkStatic(MessageSender::class)
  }

  @Test
  fun `comma separated ACIs match even with trailing commas and CRLF`() {
    val otherAci = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    val blocklist = blocklistEntries("\r\n ${aci.toString().uppercase()},\r\n$otherAci, \n${aci},\n").toSet()

    assertEquals(setOf(aci.toString(), otherAci), blocklist)
  }

  @Test
  fun `only new blocklist entries can trigger a successful write`() {
    val otherAci = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    assertNull(GitHubBlocklistUpdater.withNewEntry("\r\n ${aci.toString().uppercase()}, $otherAci, \r\n", aci.toString()))
    assertEquals("$aci\n", GitHubBlocklistUpdater.withNewEntry("", aci.toString()))
    assertEquals("$otherAci,\n$aci\n", GitHubBlocklistUpdater.withNewEntry("$otherAci,\r\n", aci.toString()))
    assertEquals("$otherAci,\n$aci\n", GitHubBlocklistUpdater.withNewEntry("$otherAci\n", aci.toString()))
  }

  @Test
  fun `added member in reporting group sends ACI and appends blocklist without needing a match`() {
    reportChange(reportingGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals("Reported Account $aci", sentMessages.single().body)
    assertEquals(reportingGroup, sentMessages.single().threadRecipient.groupId.orElseThrow())
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
    verify(exactly = 0) { BlocklistCache.shared.get() }
  }

  @Test
  fun `blocklist admins are neither announced nor reported on admission invitation acceptance or approval`() {
    val after = DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.ADMINISTRATOR)))
    reportChange(reportingGroup, after)
    reportChange(reportingGroup, after, DecryptedGroup(pendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString()))))
    reportChange(reportingGroup, after, DecryptedGroup(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString()))))

    assertEquals(emptyList<OutgoingMessage>(), sentMessages)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `an admin joining the announcement only group is still announced`() {
    reportChange(adminGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.ADMINISTRATOR))))

    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `a regular member joining alongside an admin is still reported exactly once`() {
    val admin = Recipient.resolved(recipients.createRecipient("Admin")).requireAci()
    reportChange(reportingGroup, DecryptedGroup(members = listOf(
      DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT),
      DecryptedMember(aciBytes = admin.toByteString(), role = Member.Role.ADMINISTRATOR)
    )))

    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(admin.toString()) }
  }

  @Test
  fun `a native group update taking the announcement timestamp retries only the message`() {
    val group = recipients.createGroup()
    reportingGroups = AciReportingGroups("", group.groupId.toString())
    every { MessageSender.send(any(), capture(sentMessages), any(), any(), any(), any()) } answers {
      if (sentMessages.size == 1) {
        recipients.insertOutgoingMessage(group.recipientId, "Group update", secondArg<OutgoingMessage>().sentTimeMillis)
        -1L
      } else {
        recipients.insertOutgoingMessage(secondArg<OutgoingMessage>(), thirdArg())
      }
    }

    reportChange(group.groupId, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals(2, sentMessages.size)
    assertEquals("Reported Account $aci", sentMessages.last().body)
    assertTrue(sentMessages.last().sentTimeMillis > sentMessages.first().sentTimeMillis)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
  }

  @Test
  fun `ordinary blocklist invitation reports only when accepted`() {
    val pending = DecryptedGroup(pendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    reportChange(reportingGroup, pending)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
    reportChange(reportingGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString(), role = Member.Role.DEFAULT))), pending)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
  }

  @Test
  fun `added member in admin group sends ACI without updating blocklist`() {
    reportChange(adminGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `approved join request in reporting group announces and reports the new member`() {
    val before = DecryptedGroup(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString())))
    val after = DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString())))

    reportChange(reportingGroup, after, before)

    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
  }

  @Test
  fun `accepted invitation in admin group announces the new member`() {
    val before = DecryptedGroup(pendingMembers = listOf(DecryptedPendingMember(serviceIdBytes = aci.toByteString())))
    val after = DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString())))

    reportChange(adminGroup, after, before)

    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `added member outside reporting groups does not announce or update blocklist`() {
    reportChange(otherGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals(emptyList<OutgoingMessage>(), sentMessages)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `empty settings disable join reports and reserve no Gateway destinations`() {
    reportingGroups = AciReportingGroups(announcementGroup = "", blocklistGroup = "")
    reportChange(reportingGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals(emptySet<String>(), reportingGroups.ids)
    assertEquals(emptyList<OutgoingMessage>(), sentMessages)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `moving the reporting group to announcement only stops blocklist updates`() {
    reportingGroups = AciReportingGroups(announcementGroup = reportingGroup.toString(), blocklistGroup = "")
    reportChange(reportingGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals(setOf(reportingGroup.toString()), reportingGroups.ids)
    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `blocklist group works without an announcement only group`() {
    reportingGroups = AciReportingGroups(announcementGroup = "", blocklistGroup = otherGroup.toString())
    reportChange(otherGroup, DecryptedGroup(members = listOf(DecryptedMember(aciBytes = aci.toByteString()))))

    assertEquals(setOf(otherGroup.toString()), reportingGroups.ids)
    assertEquals("Reported Account $aci", sentMessages.single().body)
    verify(exactly = 1) { GitHubBlocklistUpdater.appendAci(aci.toString()) }
  }

  @Test
  fun `blocklisted join request sends warning to the requesting group`() {
    every { BlocklistCache.shared.get() } returns blocklistEntries("$aci,\r\n").toSet()

    reportChange(otherGroup, DecryptedGroup(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString()))))

    assertEquals("!!! User: Reported Account ($aci) in blocklist has requested to join.", sentMessages.single().body)
    assertEquals(otherGroup, sentMessages.single().threadRecipient.groupId.orElseThrow())
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
  }

  @Test
  fun `unlisted join request does not send a warning`() {
    reportChange(otherGroup, DecryptedGroup(requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString()))))

    assertEquals(emptyList<OutgoingMessage>(), sentMessages)
  }

  @Test
  fun `existing members and requests are not announced again on unrelated group updates`() {
    val before = DecryptedGroup(
      members = listOf(DecryptedMember(aciBytes = aci.toByteString())),
      requestingMembers = listOf(DecryptedRequestingMember(aciBytes = aci.toByteString()))
    )

    reportChange(reportingGroup, before.copy(title = "New title"), before)

    assertEquals(emptyList<OutgoingMessage>(), sentMessages)
    verify(exactly = 0) { GitHubBlocklistUpdater.appendAci(any()) }
    verify(exactly = 0) { BlocklistCache.shared.get() }
  }

  private fun reportChange(groupId: GroupId.V2, after: DecryptedGroup, before: DecryptedGroup = DecryptedGroup()) {
    val change = GroupChangeReconstruct.reconstructGroupChange(before, after)
    BlocklistReports.report(RuntimeEnvironment.getApplication(), groupId, change, reportingGroups)
  }
}
