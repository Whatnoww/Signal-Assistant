/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedBannedMember
import org.signal.storageservice.storage.protos.groups.local.DecryptedRequestingMember
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.configuration.CommandDocument
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.assistant.integration.AssistantIntegrationTest
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.recipients.Recipient

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
internal class GatewayOperationsTest : AssistantIntegrationTest() {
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
    assertTrue(CommandController.handle(context, command))
    assertTrue(CommandController.handle(context, command)) // Job replay cannot reset or duplicate admission.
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

  private fun queuePriority(job: Job): Int = Job.Parameters::class.java.getDeclaredMethod("getQueuePriority").apply { isAccessible = true }.invoke(job.parameters) as Int
}
