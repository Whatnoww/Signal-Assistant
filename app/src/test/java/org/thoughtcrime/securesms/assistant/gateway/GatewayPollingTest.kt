/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.verify
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.network.exceptions.NonSuccessfulResponseCodeException
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCache
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.direct
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayCommandJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayRequestPollJob
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.GroupTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.groups.v2.processing.GroupsV2StateProcessor
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.recipients.Recipient

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayPollingTest : AssistantIntegrationTest() {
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
    verify(exactly = 0) { BlocklistCache.shared.get(any()) }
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

  private fun pollBackoff(result: Job.Result): Long = Job.Result::class.java.getDeclaredMethod("getBackoffInterval").apply { isAccessible = true }.invoke(result) as Long

  private fun configureMissingSource(key: GroupMasterKey = GroupMasterKey(ByteArray(GroupMasterKey.SIZE))): String {
    val source = GroupId.v2(key).toString()
    xml = xml.replace("__signal_group__v2__!REPLACE_WITH_SOURCE_ID_HEX", source)
    update(source, "groupid", source)
    update(source, "admin", "1")
    update(source, "enabled", "1")
    return source
  }
}
