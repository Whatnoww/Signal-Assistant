/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayDefaults
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup
import org.thoughtcrime.securesms.assistant.configuration.GatewayMode
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class GatewayEngineTest {
  private lateinit var db: JdbcSqliteDatabase
  private lateinit var store: GatewayStore
  private lateinit var platform: FakePlatform
  private lateinit var engine: GatewayEngine
  private val source = GatewayGroup("source", "Source", true, true, "room", true, mentionAdmins = true)
  @Before fun setup() {
    db = JdbcSqliteDatabase.createInMemory(); GatewayStore.createSchema(db); store = GatewayStore(db)
    platform = FakePlatform(source); engine = GatewayEngine(store, platform)
  }
  @After fun cleanup() = db.close()

  private fun start(sourceId: String = "source"): Long {
    engine.intake(sourceId)
    return store.requests().last { it.source == sourceId }.id
  }
  private fun prompted(id: Long) {
    repeat(3) { engine.step(id) }
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
  }
  private fun answer(id: Long) {
    val request = store.request(id)!!
    engine.answer(request.room, request.aci, 77, platform.clock + 1, "I would like to join this group.")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
  }

  private fun legacyBannedReview(): Long {
    platform.groups["room"] = platform.groups.getValue("room").copy(banned = setOf("applicant"))
    val id = start()
    store.finish(store.request(id)!!, "gateway_banned; source request unchanged")
    return id
  }

  @Test fun `internal room ban does not block automatic screening admission`() {
    platform.groups["room"] = platform.groups.getValue("room").copy(banned = setOf("applicant", "other"))
    val id = start()
    prompted(id)
    assertFalse(store.request(id)!!.data.has("admissionActor"))
    assertEquals(listOf(GatewayMutation.ADD), platform.mutations.map { it.second })
    assertEquals(setOf("other"), platform.groups.getValue("room").banned)
    assertTrue("applicant" in platform.groups.getValue("source").requests)
    assertTrue(store.session("room", "applicant").optBoolean("owned"))
    assertEquals(1, platform.sends.count { it.second == "spam" })
  }

  @Test fun `ban-blocked reviews resume automatically for their original pending source request`() {
    val id = legacyBannedReview()
    val old = store.request(id)!!
    platform.clock += 100
    platform.scheduled.clear()
    engine.intake("source")
    assertTrue(platform.scheduled.any { it.first == id })
    prompted(id)
    store.compactFinished(old)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(store.request(id)!!.data.getLong("screeningAttempt") > 0)
    assertFalse(store.request(id)!!.data.has("admissionActor"))
    assertTrue("applicant" in platform.groups.getValue("source").requests)
    engine.intake("source")
    engine.step(id)
    assertEquals(1, platform.mutations.size)
  }

  @Test fun `legacy ban recovery does not readmit resolved or changed source requests`() {
    val id = legacyBannedReview()
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 2L))
    engine.step(id)
    assertTrue(store.request(id)?.active != true)
    assertTrue(platform.mutations.isEmpty())
    val nextId = legacyBannedReview()
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = emptyMap())
    engine.step(nextId)
    assertTrue(store.request(nextId)?.active != true)
    assertTrue(platform.mutations.isEmpty())
  }

  @Test fun `automatic ban recovery still requires room administration and the ACI blocklist check`() {
    val id = legacyBannedReview()
    platform.groups["room"] = platform.groups.getValue("room").copy(botAdmin = false)
    engine.step(id)
    assertEquals(GatewayPhase.INTAKE, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
    platform.groups["room"] = platform.groups.getValue("room").copy(botAdmin = true)
    platform.blocked = setOf("applicant")
    engine.step(id)
    assertEquals(listOf(GatewayMutation.DENY), platform.mutations.map { it.second })
    assertEquals("ACI-Blocklist", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `banned applicants without credentials wait for invitation acceptance before screening`() {
    platform.groups["room"] = platform.groups.getValue("room").copy(banned = setOf("applicant"))
    platform.invitationOnly = true
    val id = start()
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_MEMBERSHIP, store.request(id)!!.phase)
    assertTrue("applicant" in platform.groups.getValue("room").invites)
    assertTrue(platform.groups.getValue("room").banned.isEmpty())
    assertTrue(platform.sends.isEmpty())
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot", "applicant"), invites = emptySet())
    prompted(id)
    assertEquals(1, platform.mutations.size)
  }

  @Test fun `normal admission prompts once and one response reaches review`() {
    val id = start(); prompted(id)
    assertEquals(listOf(GatewayMutation.ADD), platform.mutations.map { it.second })
    assertEquals(1, platform.sends.count { it.second == "spam" })
    answer(id); engine.step(id)
    assertEquals(1, platform.notifications.size)
    assertTrue(platform.groups.getValue("source").requests.containsKey("applicant"))
  }

  @Test fun `explicit admission resumes only a ban-blocked review without approving the source`() {
    val id = legacyBannedReview()
    assertEquals(GatewayPhase.FINISHED, store.request(id)!!.phase)
    val old = store.request(id)!!
    platform.clock += 100
    engine.admit("room", id, "admin")
    val resumed = store.request(id)!!
    assertEquals(GatewayPhase.INTAKE, resumed.phase)
    assertTrue(resumed.data.getLong("screeningAttempt") > 0)
    assertEquals(source.removalMillis(platform.config.defaults), resumed.data.getLong("removalMillis"))
    store.compactFinished(old) // A stale terminal worker cannot cancel the reopened review's sends.
    engine.step(id)
    repeat(3) { engine.step(id) }
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertEquals(listOf(GatewayMutation.ADD), platform.mutations.map { it.second })
    assertEquals(1, platform.sends.count { it.second == "spam" })
    assertTrue("applicant" in platform.groups.getValue("source").requests)
    engine.admit("room", id, "admin")
    engine.step(id)
    assertEquals(1, platform.mutations.size)
  }

  @Test fun `admission override rejects missing room or source admin roles and the ACI blocklist`() {
    val id = legacyBannedReview()
    val room = platform.groups.getValue("room")
    val originalSource = platform.groups.getValue("source")
    platform.groups["room"] = room.copy(admins = setOf("bot"))
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id, "admin") }
    platform.groups["room"] = room
    platform.groups["source"] = originalSource.copy(admins = setOf("bot"))
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id, "admin") }
    platform.groups["source"] = originalSource
    platform.blocked = setOf("applicant")
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id, "admin") }
    assertEquals(GatewayPhase.FINISHED, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
  }

  @Test fun `admission override rejects a changed generation a different room an unknown ID or a finished non-ban review`() {
    val id = legacyBannedReview()
    assertThrows(IllegalArgumentException::class.java) { engine.admit("other-room", id, "admin") }
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id + 1, "admin") }
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 2L))
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id, "admin") }
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 1L))
    platform.config = platform.config.copy(paused = true)
    assertThrows(GatewayPausedException::class.java) { engine.admit("room", id, "admin") }
    platform.config = platform.config.copy(paused = false)
    val blocked = store.request(id)!!
    store.save(blocked, blocked.transition { it.put("reason", "unplanned_gateway_departure") })
    assertThrows(IllegalArgumentException::class.java) { engine.admit("room", id, "admin") }
    assertTrue(platform.mutations.isEmpty())
  }

  @Test fun `admission override rechecks administrator roles when queued work runs`() {
    val id = legacyBannedReview()
    engine.admit("room", id, "admin")
    platform.groups["room"] = platform.groups.getValue("room").copy(admins = setOf("bot"))
    engine.step(id)
    assertEquals(GatewayPhase.INTAKE, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
    assertEquals("permission_error", platform.sends.single().second)
  }

  @Test fun `one reply satisfies the current shared-room batch and a later request needs another reply`() {
    val second = source.copy(id = "second", name = "Second")
    platform.addSource(second)
    val firstId = start(); prompted(firstId)
    val secondId = start("second"); prompted(secondId)
    answer(firstId)
    assertEquals(setOf(firstId, secondId), platform.notifications.single().toSet())
    val third = source.copy(id = "third", name = "Third")
    platform.addSource(third)
    val thirdId = start("third"); prompted(thirdId)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(thirdId)!!.phase)
    platform.clock += 10
    engine.answer("room", "applicant", 78, platform.clock, "I would like to join this group.")
    assertEquals(listOf(thirdId), platform.notifications.last())
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.ADD })
  }

  @Test fun `custom question belongs to its source and default question is used otherwise`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(spamText = "A custom question")))
    val id = start(); prompted(id)
    assertEquals("A custom question", platform.fields.last { it.first == "spam" }.second["spamtext"])
  }

  @Test fun `intake blocklist rejects without admission`() {
    platform.blocked = setOf("applicant")
    val id = start(); engine.step(id)
    assertFalse(store.request(id)!!.active)
    assertEquals(listOf(GatewayMutation.DENY), platform.mutations.map { it.second })
    assertFalse("applicant" in platform.groups.getValue("source").members)
  }

  @Test fun `blocklisted admin-disabled source stays pending and gets a manual-action result`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(admin = false)))
    platform.blocked = setOf("applicant")
    val id = start(); engine.step(id)
    assertTrue(platform.mutations.isEmpty())
    assertTrue(store.request(id)!!.data.getString("reason").contains("manual action required"))
    assertTrue("applicant" in platform.groups.getValue("source").requests)
  }

  @Test fun `missing blocklist cache pauses intake without admission`() {
    platform.blocked = null
    val id = start(); engine.step(id)
    assertEquals(GatewayPhase.INTAKE, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
  }

  @Test fun `new blocklist match before approval denies directly and never approves`() {
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.blocked = setOf("applicant")
    engine.step(id)
    assertEquals(GatewayMutation.DENY, platform.mutations.last().second)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.APPROVE })
    assertEquals("ACI-Blocklist", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `caller must administer the selected source for either decision`() {
    val id = start(); prompted(id)
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", store.request(id)!!.number, "outsider", false) }
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", store.request(id)!!.number, "outsider", true) }
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
  }

  @Test fun `only opted in sources let room admins approve and deny`() {
    platform.addSource(source.copy(id = "second", mode = GatewayMode.INCLUDE_ROOM_ADMINS))
    platform.addSource(source.copy(id = "third", mode = GatewayMode.INCLUDE_ROOM_ADMINS))
    platform.groups["room"] = platform.groups.getValue("room").copy(admins = setOf("reviewer", "bot"))
    val first = start()
    val second = start("second")
    val third = start("third")
    for (approve in listOf(true, false)) {
      assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", 1, "reviewer", approve) }
      assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", 2, "outsider", approve) }
    }
    engine.decide("room", "applicant", 2, "reviewer", true)
    engine.step(second)
    assertEquals("approved", store.request(second)!!.data.getString("reason"))
    engine.decide("room", "applicant", 3, "reviewer", false)
    engine.step(third)
    assertEquals("denied", store.request(third)!!.data.getString("reason"))
    assertEquals(GatewayPhase.INTAKE, store.request(first)!!.phase)
    engine.decide("room", "applicant", 1, "admin", false)
    engine.step(first)
    assertEquals("denied", store.request(first)!!.data.getString("reason"))
  }

  @Test fun `pending delegated decisions lose authority after mode reset or room demotion`() {
    val delegated = source.copy(mode = GatewayMode.INCLUDE_ROOM_ADMINS)
    platform.addSource(delegated)
    val id = start()
    prompted(id)
    answer(id)
    val room = platform.groups.getValue("room")
    for (reset in listOf(true, false)) {
      platform.addSource(delegated)
      platform.groups["room"] = room.copy(admins = room.admins + "reviewer")
      engine.decide("room", "applicant", null, "reviewer", approve = reset)
      if (reset) platform.addSource(source) else platform.groups["room"] = room
      engine.step(id)
      assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
      assertFalse(store.request(id)!!.data.has("actor"))
      assertFalse(platform.mutations.any { it.second == GatewayMutation.APPROVE || it.second == GatewayMutation.DENY })
    }
    engine.decide("room", "applicant", null, "admin", false)
    engine.step(id)
    assertEquals("denied", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `room approval still requires source actions and enforces the blocklist`() {
    val delegated = source.copy(mode = GatewayMode.INCLUDE_ROOM_ADMINS)
    platform.addSource(delegated.copy(admin = false))
    platform.groups["room"] = platform.groups.getValue("room").copy(admins = setOf("reviewer", "bot"))
    val id = start()
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", null, "reviewer", true) }
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", null, "reviewer", false) }
    platform.addSource(delegated)
    engine.decide("room", "applicant", null, "reviewer", true)
    platform.blocked = setOf("applicant")
    engine.step(id)
    assertEquals(listOf(id to GatewayMutation.DENY), platform.mutations)
    assertEquals("ACI-Blocklist", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `displayed number resolves its source independently of the database id`() {
    store.intake(source, "someone-else", 1, GatewayDefaults(), platform.clock)
    platform.addSource(source.copy(id = "second"))
    val first = start()
    val second = start("second")
    platform.groups["second"] = platform.groups.getValue("second").copy(admins = setOf("other-admin", "bot"))
    assertTrue(first > 1)
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", 2, "admin", true) }
    engine.decide("room", "applicant", 1, "admin", true)
    engine.step(first)
    assertEquals("approved", store.request(first)!!.data.getString("reason"))
    assertEquals(GatewayPhase.INTAKE, store.request(second)!!.phase)
    assertTrue("applicant" in platform.groups.getValue("second").requests)
  }

  @Test fun `commands received before a new session cannot approve or deny its reused number`() {
    val old = start()
    val receivedAt = platform.clock + 1
    store.finish(store.request(old)!!, "manual")
    platform.clock += 1000
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 2L))
    val fresh = start()
    assertEquals(1L, store.request(fresh)!!.number)
    listOf(true, false).forEach { approve ->
      listOf(null, 1L).forEach { number ->
        assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", number, "admin", approve, receivedAt) }
      }
    }
    assertEquals(GatewayPhase.INTAKE, store.request(fresh)!!.phase)
    assertTrue(platform.mutations.isEmpty())
    engine.decide("room", "applicant", 1, "admin", true)
    engine.step(fresh)
    assertEquals("approved", store.request(fresh)!!.data.getString("reason"))
  }

  @Test fun `source admins can approve before admission a prompt or an applicant response`() {
    listOf(GatewayPhase.INTAKE, GatewayPhase.WAITING_FOR_MEMBERSHIP, GatewayPhase.PROMPTING, GatewayPhase.WAITING_FOR_RESPONSE).forEachIndexed { steps, phase ->
      val room = "room-$steps"
      val policy = source.copy(id = "source-$steps", destination = room)
      platform.groups[room] = platform.groups.getValue("room").copy(id = room)
      platform.addSource(policy)
      val id = start(policy.id)
      when (phase) {
        GatewayPhase.INTAKE -> Unit
        GatewayPhase.WAITING_FOR_MEMBERSHIP -> { platform.invitationOnly = true; engine.step(id); platform.invitationOnly = false }
        GatewayPhase.PROMPTING -> engine.step(id)
        GatewayPhase.WAITING_FOR_RESPONSE -> prompted(id)
        else -> error("Unexpected fixture phase")
      }
      assertEquals(phase, store.request(id)!!.phase)

      engine.decide(room, "applicant", store.request(id)!!.number, "admin", true)
      engine.step(id)

      assertEquals("approved", store.request(id)!!.data.getString("reason"))
      assertTrue("applicant" in platform.groups.getValue(policy.id).members)
      platform.clock += policy.removalMillis(GatewayDefaults()) + 1
      engine.step(id) // Already scheduled screening timers cannot deny the approved member.
      assertTrue("applicant" in platform.groups.getValue(policy.id).members)
    }
    assertTrue(platform.notifications.isEmpty())
    assertFalse(platform.sends.any { it.second == "spam_reminder" })
  }

  @Test fun `early approval still denies a newly blocklisted applicant without admission`() {
    val id = start()
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.blocked = setOf("applicant")
    engine.step(id)
    assertEquals("ACI-Blocklist", store.request(id)!!.data.getString("reason"))
    assertEquals(listOf(GatewayMutation.DENY), platform.mutations.map { it.second })
    assertFalse("applicant" in platform.groups.getValue("source").members)
  }

  @Test fun `early approval cannot bypass disabled source administrative actions`() {
    val id = start()
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(admin = false)))
    assertThrows(IllegalArgumentException::class.java) { engine.decide("room", "applicant", store.request(id)!!.number, "admin", true) }
    assertEquals(GatewayPhase.INTAKE, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
  }

  @Test fun `early approval losing human permission resumes screening without inventing a reply`() {
    val id = start(); engine.step(id)
    assertEquals(GatewayPhase.PROMPTING, store.request(id)!!.phase)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    val group = platform.groups.getValue("source")
    platform.groups["source"] = group.copy(admins = setOf("bot"))
    engine.step(id)
    assertEquals(GatewayPhase.PROMPTING, store.request(id)!!.phase)
    assertFalse(store.request(id)!!.data.has("replyId"))
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(platform.notifications.isEmpty())
    platform.groups["source"] = group
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `early approval waits for current bot permission and can resume without a reply`() {
    val id = start()
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    val group = platform.groups.getValue("source")
    platform.groups["source"] = group.copy(botAdmin = false)
    engine.step(id)
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    assertTrue(platform.mutations.isEmpty())
    platform.groups["source"] = group
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `early approval only resolves its selected shared-room request`() {
    platform.addSource(source.copy(id = "second"))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    engine.decide("room", "applicant", store.request(first)!!.number, "admin", true)
    engine.step(first); engine.step(first)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(second)!!.phase)
    assertTrue("applicant" in platform.groups.getValue("room").members)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.CLEANUP })
    answer(second)
    assertEquals(listOf(second), platform.notifications.single())
  }

  @Test fun `same-group approval makes membership permanent before any screening response`() {
    repeat(4) { steps ->
      val policy = source.copy(id = "same-$steps", destination = "same-$steps")
      platform.addSource(policy)
      val id = start(policy.id)
      repeat(steps) { engine.step(id) }
      engine.decide(policy.id, "applicant", store.request(id)!!.number, "admin", true)
      engine.step(id)
      assertEquals("approved", store.request(id)!!.data.getString("reason"))
      assertFalse(store.session(policy.id, "applicant").optBoolean("owned"))
      platform.clock += policy.removalMillis(GatewayDefaults()) + 1
      engine.step(id)
      assertTrue("applicant" in platform.groups.getValue(policy.id).members)
    }
    assertFalse(platform.mutations.any { it.second in setOf(GatewayMutation.REMOVE, GatewayMutation.DENY, GatewayMutation.CLEANUP) })
  }

  @Test fun `an approval claimed during admission cannot be overwritten by admission completion`() {
    val id = start()
    platform.onMutation = { _, operation ->
      if (operation == GatewayMutation.ADD) engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    }
    engine.step(id)
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
    assertFalse(platform.sends.any { it.second == "spam" })
  }

  @Test fun `same-group native approval stays confirmed if the actor loses their role after the operation`() {
    platform.config = platform.config.copy(groups = mapOf("source" to source.copy(destination = "source")))
    val id = start()
    engine.decide("source", "applicant", store.request(id)!!.number, "admin", true)
    platform.onGroup = { group ->
      val state = platform.groups.getValue(group)
      if (group == "source" && "applicant" in state.members) platform.groups[group] = state.copy(admins = setOf("bot"))
    }
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
    assertTrue("applicant" in platform.groups.getValue("source").members)
    assertFalse(store.session("source", "applicant").optBoolean("owned"))
  }

  @Test fun `an early approval winning timeout validation prevents timeout denial`() {
    val id = start(); prompted(id)
    platform.clock += source.removalMillis(GatewayDefaults()) + 1
    var reads = 0
    platform.onGroup = { group ->
      if (group == "source" && ++reads == 2) engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    }
    engine.step(id)
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `human role lost after claiming approval prevents the mutation`() {
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.groups["source"] = platform.groups.getValue("source").copy(admins = emptySet())
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.APPROVE })
  }

  @Test fun `lost bot administrative permission leaves approval in progress without mutation`() {
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = false)
    engine.step(id)
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.APPROVE })
  }

  @Test fun `throttle and emergency pause freeze work without disabling other sources`() {
    val id = start(); prompted(id)
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(throttle = true)))
    platform.clock += 10; engine.step(id)
    assertTrue(store.request(id)!!.data.has("pausedAt"))
    val sends = platform.sends.size
    platform.clock += 1000000000; engine.step(id)
    assertEquals(sends, platform.sends.size)
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source))
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    platform.config = platform.config.copy(paused = true)
    engine.step(id)
    assertTrue(store.request(id)!!.data.has("pausedAt"))
  }

  @Test fun `invitation fallback waits and uses a separate admission timeout`() {
    platform.invitationOnly = true
    val id = start(); engine.step(id); engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_MEMBERSHIP, store.request(id)!!.phase)
    assertTrue(platform.sends.isEmpty())
    platform.clock += source.admissionMillis(GatewayDefaults()) + 1
    engine.step(id)
    assertEquals(GatewayMutation.DENY, platform.mutations.last().second)
  }

  @Test fun `interrupted admission never blindly re-adds a removed applicant`() {
    val id = start()
    val request = store.request(id)!!
    store.save(request, request.transition(GatewayPhase.ADMITTING) { it.put("admissionAt", platform.clock) })
    engine.step(id)
    assertTrue(platform.mutations.isEmpty())
    assertEquals(GatewayPhase.FINISHED, store.request(id)!!.phase)
    assertTrue(store.request(id)!!.data.getString("reason").contains("source request unchanged"))
  }

  @Test fun `manual departure finishes every related source and does not touch native requests`() {
    platform.addSource(source.copy(id = "second"))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot"))
    engine.departed("room", "applicant", manual = true)
    engine.step(first)
    assertFalse(store.request(first)!!.active); assertFalse(store.request(second)!!.active)
    engine.intake("source")
    assertEquals(2, store.requests().size)
    assertEquals(1, platform.mutations.size)
    assertTrue("applicant" in platform.groups.getValue("source").requests)
  }

  @Test fun `external approval affects one request and preserves shared Gateway membership`() {
    platform.addSource(source.copy(id = "second"))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = emptyMap(), members = setOf("bot", "applicant"))
    engine.step(first); engine.step(first)
    assertTrue(store.request(second)!!.active)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.CLEANUP })
    assertTrue("applicant" in platform.groups.getValue("room").members)
  }

  @Test fun `voluntary or unknown departure denies each shared source review and cannot resume screening`() {
    platform.addSource(source.copy(id = "second"))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot"))
    engine.step(first)
    GatewayEngine(store, platform).step(second)
    assertEquals("spam_test_failed_departure", store.request(first)!!.data.getString("reason"))
    assertEquals("spam_test_failed_departure", store.request(second)!!.data.getString("reason"))
    assertEquals(2, platform.mutations.count { it.second == GatewayMutation.DENY })
    val prompts = platform.sends.count { it.second == "spam" }
    platform.clock += source.removalMillis(GatewayDefaults())
    engine.answer("room", "applicant", 123, platform.clock, "I would like to join this group.")
    engine.step(first)
    assertEquals(prompts, platform.sends.count { it.second == "spam" })
    assertTrue(platform.notifications.isEmpty())
  }

  @Test fun `departure honours admin disabled and permission loss without source mutation`() {
    val id = start(); prompted(id)
    platform.config = platform.config.copy(groups = platform.config.groups + (source.id to source.copy(admin = false)))
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot"))
    engine.step(id)
    assertTrue(store.request(id)!!.data.getString("reason").contains("manual action required"))
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    assertTrue("applicant" in platform.groups.getValue("source").requests)
  }

  @Test fun `departure denial persists across restart and retries after bot permissions return`() {
    val id = start(); prompted(id)
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot"))
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = false)
    engine.step(id)
    assertEquals(GatewayPhase.DENYING, store.request(id)!!.phase)
    assertTrue(store.request(id)!!.data.getBoolean("departed"))
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = true)
    GatewayEngine(store, platform).step(id)
    assertEquals("spam_test_failed_departure", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `a delayed departure event cannot deny a newer request generation`() {
    val old = start(); prompted(old)
    val departureAt = platform.clock + 1
    platform.clock += 2
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 2L))
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot"))
    val fresh = start()
    engine.departed("room", "applicant", before = departureAt)
    assertEquals(GatewayPhase.DENYING, store.request(old)!!.phase)
    assertEquals(GatewayPhase.INTAKE, store.request(fresh)!!.phase)
    platform.departureTime = departureAt
    engine.step(fresh)
    assertEquals(GatewayPhase.PROMPTING, store.request(fresh)!!.phase)
    assertFalse(platform.mutations.any { it.first == fresh && it.second == GatewayMutation.DENY })
  }

  @Test fun `pre-existing Gateway members are never owned or cleaned up`() {
    platform.groups["room"] = platform.groups.getValue("room").copy(members = setOf("bot", "applicant"))
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", false)
    engine.step(id); engine.step(id)
    assertFalse(platform.mutations.any { it.second in setOf(GatewayMutation.ADD, GatewayMutation.CLEANUP) })
    assertTrue("applicant" in platform.groups.getValue("room").members)
  }

  @Test fun `same-group approval is local confirmation and denial removes admitted member`() {
    platform.config = platform.config.copy(groups = mapOf("source" to source.copy(destination = "source")))
    val id = start(); prompted(id); answer(id)
    engine.decide("source", "applicant", store.request(id)!!.number, "admin", true)
    engine.step(id)
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.APPROVE })
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
    assertTrue("applicant" in platform.groups.getValue("source").members)
  }

  @Test fun `unanswered reminder is sent once and an answer starts a separate review window`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(spamText = "What brings you here?")))
    val id = start(); prompted(id)
    platform.clock += source.reminderMillis(GatewayDefaults())
    engine.step(id); engine.step(id)
    assertEquals(1, platform.sends.count { it.second == "spam_reminder" })
    assertEquals("What brings you here?", platform.fields.single { it.first == "spam_reminder" }.second["spamtext"])
    answer(id)
    platform.clock += source.removalMillis(GatewayDefaults()) - source.reminderMillis(GatewayDefaults())
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertEquals(1, platform.sends.count { it.second == "administrator_reminder" })
  }

  @Test fun `same-group approval preserves permanent room membership after another source finishes`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(destination = "source")))
    platform.addSource(source.copy(id = "second", destination = "source"))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    engine.answer("source", "applicant", 77, platform.clock + 1, "I would like to join this group.")
    engine.decide("source", "applicant", store.request(first)!!.number, "admin", true); engine.step(first)
    engine.decide("source", "applicant", store.request(second)!!.number, "admin", false); engine.step(second)
    engine.step(second)
    assertTrue("applicant" in platform.groups.getValue("source").members)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.CLEANUP })
  }

  @Test fun `same-group denial removes the provisional member and correlates the departure`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(destination = "source")))
    val id = start(); prompted(id)
    engine.decide("source", "applicant", store.request(id)!!.number, "admin", false)
    engine.step(id)
    store.finishDeparture("source", "applicant")
    assertEquals("denied", store.request(id)!!.data.getString("reason"))
    assertFalse("applicant" in platform.groups.getValue("source").members)
  }

  @Test fun `a revoked same-group denial restores the review without claiming a later departure`() {
    platform.addSource(source.copy(destination = "source"))
    val id = start()
    prompted(id)
    engine.decide("source", "applicant", null, "admin", false)
    platform.onMutation = { _, operation -> if (operation == GatewayMutation.REMOVE) throw GatewayRoleChangedException() }
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertFalse(store.session("source", "applicant").has("removingRequest"))
    assertTrue("applicant" in platform.groups.getValue("source").members)
  }

  @Test fun `same-group local confirmation rechecks human authorization after the blocklist check`() {
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(destination = "source")))
    val id = start(); prompted(id); answer(id)
    engine.decide("source", "applicant", store.request(id)!!.number, "admin", true)
    platform.onBlocklist = { platform.groups["source"] = platform.groups.getValue("source").copy(admins = setOf("bot")) }
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.APPROVE })
  }

  @Test fun `a qualifying response winning during timeout validation prevents timeout denial`() {
    val id = start(); prompted(id)
    platform.clock += source.removalMillis(GatewayDefaults()) + 1
    var reads = 0
    platform.onGroup = { group ->
      if (group == "source" && ++reads == 2) store.satisfy("room", "applicant", 88, platform.clock)
    }
    engine.step(id)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
  }

  @Test fun `manual finish winning during approval check cannot be overwritten`() {
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.onBlocklist = { store.finishDeparture("room", "applicant") }
    engine.step(id)
    assertEquals("unplanned_gateway_departure", store.request(id)!!.data.getString("reason"))
    assertFalse(platform.mutations.any { it.second == GatewayMutation.APPROVE })
  }

  @Test fun `a fast response survives a pending native receipt and restart`() {
    val id = start()
    platform.pendingReceipt = true
    engine.step(id)
    engine.answer("room", "applicant", 78, platform.clock + 1, "I would like to join this group.")
    assertEquals(78L, store.request(id)!!.data.getLong("deferredReplyId"))
    platform.pendingReceipt = false
    val recovered = GatewayEngine(store, platform)
    recovered.step(id)
    assertEquals(listOf(78L), platform.replayed)
    recovered.answer("room", "applicant", 78, platform.clock + 1, "I would like to join this group.")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertEquals(1, platform.notifications.size)
  }

  @Test fun `a failed prompt discards the deferred reply and leaves the source request pending`() {
    val id = start()
    platform.pendingReceipt = true
    engine.step(id)
    engine.answer("room", "applicant", 78, platform.clock + 1, "I would like to join this group.")
    assertEquals(78L, store.request(id)!!.data.getLong("deferredReplyId"))

    platform.pendingReceipt = false
    platform.failedMessageId = store.request(id)!!.data.getLong("promptId")
    GatewayEngine(GatewayStore(db), platform).step(id)

    assertEquals("prompt_delivery_failed; source request unchanged", store.request(id)!!.data.getString("reason"))
    assertEquals(id to platform.clock, platform.scheduled.last())
    assertTrue("applicant" in platform.groups.getValue("source").requests)
    assertTrue(platform.replayed.isEmpty())
    assertTrue(platform.notifications.isEmpty())
  }

  @Test fun `a reply before a queued prompt actually sends cannot satisfy that future prompt`() {
    val id = start()
    platform.pendingReceipt = true
    engine.step(id)
    val earlierReply = platform.clock + 1
    engine.answer("room", "applicant", 78, earlierReply, "I would like to join this group.")
    platform.clock += 100
    platform.pendingReceipt = false
    engine.step(id)
    engine.answer("room", "applicant", 78, earlierReply, "I would like to join this group.")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(platform.notifications.isEmpty())
    engine.answer("room", "applicant", 79, platform.clock + 1, "I would like to join this group.")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
  }

  @Test fun `a new native request generation can proceed after a manual finish`() {
    val old = start(); prompted(old)
    store.finishDeparture("room", "applicant")
    platform.groups["source"] = platform.groups.getValue("source").copy(requests = mapOf("applicant" to 2))
    val fresh = start()
    assertTrue(fresh > old)
    assertEquals(2L, store.request(fresh)!!.generation)
  }

  @Test fun `cleanup in progress defers intake until the room has been reconciled`() {
    store.saveSession("room", "applicant", org.json.JSONObject().put("cleaning", true))
    engine.intake("source")
    assertTrue(store.requests().isEmpty())
  }

  @Test fun `bot permission recovery can retry the existing approval claim`() {
    val id = start(); prompted(id); answer(id)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = false)
    engine.step(id)
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = true)
    engine.decide("room", "applicant", store.request(id)!!.number, "admin", true)
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `confirmed admission sends its prompt before yielding to another applicant`() {
    val id = start()
    platform.scheduled.clear()
    engine.step(id)
    assertEquals(GatewayPhase.PROMPTING, store.request(id)!!.phase)
    assertEquals(1, platform.sends.count { it.second == "spam" })
    assertFalse(platform.scheduled.any { it.first == id && it.second <= platform.clock })
  }

  @Test fun `receipt confirmation and unchanged waiting work perform no online lookups`() {
    val id = start(); engine.step(id)
    platform.configReads.clear(); platform.groupReads.clear()
    engine.step(id)
    repeat(10) { engine.step(id) }
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(platform.configReads.none { it })
    assertTrue(platform.groupReads.none { it.second })
    assertEquals(1, platform.sends.count { it.second == "spam" })
  }

  @Test fun `repeated discovery does not reschedule applicants already being reviewed`() {
    val id = start(); prompted(id)
    platform.scheduled.clear(); platform.configReads.clear(); platform.groupReads.clear()
    repeat(10) { engine.intake("source") }
    assertTrue(platform.scheduled.isEmpty())
    assertTrue(platform.configReads.none { it })
    assertTrue(platform.groupReads.none { it.second })
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
  }

  @Test fun `short replies repeat the question without passing or extending the deadline`() {
    platform.config = platform.config.copy(defaults = platform.config.defaults.copy(minResponseChars = 20))
    val id = start(); prompted(id)
    val promptAt = store.request(id)!!.data.getLong("promptAt")
    engine.answer("room", "applicant", 77, platform.clock + 1, "Yes")
    engine.answer("room", "applicant", 77, platform.clock + 1, "Yes")
    engine.answer("room", "applicant", 78, platform.clock + 2, "No")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertEquals(promptAt, store.request(id)!!.data.getLong("promptAt"))
    assertEquals(1, platform.sends.count { it.second == "response_too_short" })
    assertEquals("20", platform.fields.last().second["min_response_chars"])
    assertEquals(platform.config.defaults.spamText, platform.fields.last().second["spamtext"])
    assertTrue(platform.notifications.isEmpty())
    engine.answer("room", "applicant", 79, platform.clock + 3, "I would like to discuss photography.")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    engine.step(id)
    assertEquals(1, platform.sends.count { it.second == "waiting_for_review" })
    assertEquals(1, platform.notifications.size)
  }

  @Test fun `length counts Unicode code points and ignores padding and format characters`() {
    assertEquals(2, GatewayScreening.responseCharacters("😀😀"))
    assertEquals(3, GatewayScreening.responseCharacters("  Y e s\t\n\u00a0\u200b\u200d"))
    assertEquals(0, GatewayScreening.responseCharacters("\u0000\u200b\u00a0 "))
    platform.config = platform.config.copy(defaults = platform.config.defaults.copy(minResponseChars = 4))
    val id = start(); prompted(id)
    engine.answer("room", "applicant", 77, platform.clock + 1, "😀😀")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    engine.answer("room", "applicant", 78, platform.clock + 2, "😀😀😀😀")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
  }

  @Test fun `shared rooms apply each sources minimum without combining short messages`() {
    platform.addSource(source.copy(minResponseChars = 5))
    platform.addSource(source.copy(id = "second", minResponseChars = 10))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    engine.answer("room", "applicant", 77, platform.clock + 1, "12345")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(first)!!.phase)
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(second)!!.phase)
    assertEquals(listOf(first), platform.notifications.single())
    engine.answer("room", "applicant", 78, platform.clock + 2, "67890")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(second)!!.phase)
    engine.answer("room", "applicant", 79, platform.clock + 3, "1234567890")
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(second)!!.phase)
    assertEquals(listOf(second), platform.notifications.last())
  }

  @Test fun `deferred short response is revalidated after receipt recovery`() {
    platform.config = platform.config.copy(defaults = platform.config.defaults.copy(minResponseChars = 20))
    val id = start()
    platform.pendingReceipt = true
    engine.step(id)
    engine.answer("room", "applicant", 77, platform.clock + 1, "Yes")
    platform.pendingReceipt = false
    GatewayEngine(store, platform).step(id)
    engine.answer("room", "applicant", 77, platform.clock + 1, "Yes")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(platform.notifications.isEmpty())
    assertEquals(1, platform.sends.count { it.second == "response_too_short" })
  }

  @Test fun `old or expired answers neither qualify nor produce a short-answer reminder`() {
    platform.config = platform.config.copy(defaults = platform.config.defaults.copy(minResponseChars = 20))
    val id = start(); prompted(id)
    engine.answer("room", "applicant", 77, platform.clock - 1, "Yes")
    engine.answer("room", "applicant", 78, platform.clock + source.removalMillis(platform.config.defaults), "A long enough answer to the question")
    assertEquals(GatewayPhase.WAITING_FOR_RESPONSE, store.request(id)!!.phase)
    assertTrue(platform.notifications.isEmpty())
    assertFalse(platform.sends.any { it.second == "response_too_short" })
  }


  @Test fun `an approval during notification recovery stops the overdue admin reminder`() {
    val id = start()
    prompted(id)
    // Simulate a restart after the answer transaction but before notifying reviewers.
    store.satisfy("room", "applicant", 77, platform.clock)
    platform.clock += source.adminReminderMillis(platform.config.defaults)
    platform.onNotify = { engine.decide("room", "applicant", null, "admin", true) }

    GatewayEngine(GatewayStore(db), platform).step(id)

    assertEquals(listOf(id), platform.notifications.single())
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    assertFalse(platform.sends.any { it.second == "administrator_reminder" })
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `review timers start with the accepted answer and send one reminder at twelve hours`() {
    val id = start(); prompted(id)
    platform.clock += 10 * 3_600_000L
    answer(id)
    val reviewAt = platform.clock
    assertEquals(reviewAt, store.request(id)!!.data.getLong("reviewAt"))
    platform.clock = reviewAt + 12 * 3_600_000L - 1
    engine.step(id)
    assertFalse(platform.sends.any { it.second == "administrator_reminder" })
    assertEquals(id to reviewAt + 12 * 3_600_000L, platform.scheduled.last())
    platform.clock++
    engine.step(id)
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertEquals(1, platform.sends.count { it.second == "administrator_reminder" })
    assertEquals("60", platform.fields.last().second["remaining_hours"])
    assertEquals(id to reviewAt + 72 * 3_600_000L, platform.scheduled.last())
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    assertTrue(platform.configReads.any { it })
    assertTrue(platform.groupReads.contains("source" to true))
  }

  @Test fun `isolated outcome is sent before the applicant is removed from the lobby`() {
    val room = platform.config.groups.getValue("room").copy(isolateUsers = true)
    platform.config = platform.config.copy(groups = platform.config.groups + ("room" to room))
    val id = start()
    prompted(id)
    answer(id)
    platform.clock += 72 * 3_600_000L
    engine.step(id)
    platform.pendingReceipt = true
    engine.step(id)
    assertEquals("outcome", platform.sends.last().second)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.CLEANUP })
    platform.pendingReceipt = false
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.CLEANUP })
    assertEquals(1, platform.sends.count { it.second == "outcome" })
  }

  @Test fun `review auto denial occurs at seventy two hours and uses native denial and lobby cleanup`() {
    val id = start(); prompted(id); answer(id)
    val reviewAt = platform.clock
    platform.clock = reviewAt + 72 * 3_600_000L - 1
    engine.step(id)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    platform.clock++
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.DENY })
    assertFalse("applicant" in platform.groups.getValue("source").requests)
    engine.step(id)
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.CLEANUP })
    assertFalse("applicant" in platform.groups.getValue("room").members)
    engine.step(id)
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.DENY })
  }

  @Test fun `overdue recovery denies without sending an obsolete reminder`() {
    val id = start(); prompted(id); answer(id)
    platform.clock += 80 * 3_600_000L
    engine.step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
    assertFalse(platform.sends.any { it.second == "administrator_reminder" })
  }

  @Test fun `each source snapshots its review periods and one timeout leaves other reviews active`() {
    platform.addSource(source.copy(id = "second", adminReminderHours = 24, autoDenyHours = 96))
    val first = start(); prompted(first)
    val second = start("second"); prompted(second)
    answer(first)
    platform.config = platform.config.copy(defaults = platform.config.defaults.copy(adminReminderHours = 1, autoDenyHours = 2))
    platform.clock += 12 * 3_600_000L
    engine.step(first); engine.step(second)
    assertEquals(listOf(first to "administrator_reminder"), platform.sends.filter { it.second == "administrator_reminder" })
    platform.clock += 60 * 3_600_000L
    engine.step(first); engine.step(second); engine.step(first)
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(second)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.CLEANUP })
    assertTrue("applicant" in platform.groups.getValue("room").members)
    assertTrue("applicant" in platform.groups.getValue("second").requests)
  }

  @Test fun `extra answers do not postpone the administrator deadline`() {
    val id = start(); prompted(id); answer(id)
    val reviewAt = platform.clock
    platform.clock += 71 * 3_600_000L
    engine.answer("room", "applicant", 78, platform.clock, "Here is some more information")
    assertEquals(reviewAt, store.request(id)!!.data.getLong("reviewAt"))
    platform.clock += 3_600_000L
    engine.step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `pause freezes review reminder and auto denial across restart`() {
    val id = start(); prompted(id); answer(id)
    val reviewAt = platform.clock
    platform.clock += 6 * 3_600_000L
    platform.config = platform.config.copy(paused = true)
    engine.step(id)
    platform.clock += 100 * 3_600_000L
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertFalse(platform.sends.any { it.second == "administrator_reminder" })
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    platform.config = platform.config.copy(paused = false)
    engine.step(id)
    val resumedAt = reviewAt + 100 * 3_600_000L
    assertEquals(resumedAt, store.request(id)!!.data.getLong("reviewAt"))
    platform.clock = resumedAt + 12 * 3_600_000L
    engine.step(id)
    assertEquals(1, platform.sends.count { it.second == "administrator_reminder" })
    platform.clock = resumedAt + 72 * 3_600_000L
    engine.step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `legacy reviews receive a full window on recovery without resetting on the next restart`() {
    val id = start(); prompted(id); answer(id)
    val row = store.request(id)!!
    store.save(row, row.transition { it.remove("reviewAt"); it.remove("adminReminderMillis"); it.remove("autoDenyMillis") })
    platform.clock += 1000 * 3_600_000L
    GatewayEngine(GatewayStore(db), platform).step(id)
    val recoveredAt = platform.clock
    assertEquals(recoveredAt, store.request(id)!!.data.getLong("reviewAt"))
    assertEquals(GatewayPhase.WAITING_FOR_DECISION, store.request(id)!!.phase)
    platform.clock += 72 * 3_600_000L
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `a claimed manual approval wins over the review deadline`() {
    val id = start(); prompted(id); answer(id)
    platform.clock += 72 * 3_600_000L
    engine.decide("room", "applicant", null, "admin", true)
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    assertFalse(platform.sends.any { it.second == "administrator_reminder" })
  }

  @Test fun `approval racing review timeout validation wins the version guard`() {
    val id = start(); prompted(id); answer(id)
    platform.clock += 72 * 3_600_000L
    platform.onGroup = {
      platform.onGroup = {}
      engine.decide("room", "applicant", null, "admin", true)
    }
    engine.step(id)
    assertEquals(GatewayPhase.APPROVING, store.request(id)!!.phase)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    engine.step(id)
    assertEquals("approved", store.request(id)!!.data.getString("reason"))
  }

  @Test fun `review deadline reconciles external approval cancellation and a replaced native request`() {
    listOf("approved", "cancelled", "replaced").forEach { outcome ->
      platform.addSource(source.copy(id = outcome))
      val id = start(outcome); prompted(id)
      answer(id)
      val before = platform.groups.getValue(outcome)
      platform.groups[outcome] = when (outcome) {
        "approved" -> before.copy(requests = emptyMap(), members = before.members + "applicant")
        "cancelled" -> before.copy(requests = emptyMap())
        else -> before.copy(requests = mapOf("applicant" to 2L))
      }
      platform.clock += 72 * 3_600_000L
      engine.step(id)
      assertEquals(GatewayPhase.FINISHED, store.request(id)!!.phase)
      assertFalse(platform.mutations.any { it.first == id && it.second == GatewayMutation.DENY })
    }
  }

  @Test fun `automatic review denial retries permission loss without a busy loop or duplicate warning`() {
    val id = start(); prompted(id); answer(id)
    platform.clock += 72 * 3_600_000L
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = false)
    platform.scheduled.clear()
    engine.step(id)
    GatewayEngine(GatewayStore(db), platform).step(id)
    assertEquals(GatewayPhase.DENYING, store.request(id)!!.phase)
    assertTrue(platform.scheduled.all { it.first == id && it.second == platform.clock + 15 * 60_000L })
    assertEquals(1, platform.sends.count { it.second == "permission_error" })
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
    platform.groups["source"] = platform.groups.getValue("source").copy(botAdmin = true)
    engine.step(id)
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.DENY })
  }

  @Test fun `automatic review denial without source admin actions leaves the native request pending`() {
    val id = start(); prompted(id); answer(id)
    platform.config = platform.config.copy(groups = platform.config.groups + ("source" to source.copy(admin = false)))
    platform.clock += 72 * 3_600_000L
    engine.step(id)
    assertEquals("review_expired; source request pending; manual action required", store.request(id)!!.data.getString("reason"))
    assertTrue("applicant" in platform.groups.getValue("source").requests)
    assertFalse(platform.mutations.any { it.second == GatewayMutation.DENY })
  }

  @Test fun `same-group review timeout removes provisional membership and retains its timeout reason`() {
    platform.config = platform.config.copy(groups = mapOf("source" to source.copy(destination = "source")))
    val id = start(); prompted(id); answer(id)
    platform.clock += 72 * 3_600_000L
    engine.step(id)
    store.finishDeparture("source", "applicant")
    assertEquals("review_expired", store.request(id)!!.data.getString("reason"))
    assertEquals(1, platform.mutations.count { it.second == GatewayMutation.REMOVE })
    assertFalse("applicant" in platform.groups.getValue("source").members)
  }

  private class FakePlatform(source: GatewayGroup) : GatewayPlatform {
    var clock = 100000L
    var config = GatewayConfiguration(true, false, GatewayDefaults(), mapOf(source.id to source, "room" to GatewayGroup("room", "Room", false)), emptyMap(), emptyMap())
    val groups = mutableMapOf<String, GatewayGroupState>()
    var blocked: Set<String>? = emptySet()
    var invitationOnly = false
    var pendingReceipt = false
    var failedMessageId: Long? = null
    var departureTime: Long? = null
    var onGroup: (String) -> Unit = {}
    var onBlocklist: () -> Unit = {}
    var onNotify: () -> Unit = {}
    var onMutation: (GatewayRequest, GatewayMutation) -> Unit = { _, _ -> }
    val replayed = mutableListOf<Long>()
    val mutations = mutableListOf<Pair<Long, GatewayMutation>>()
    val sends = mutableListOf<Pair<Long, String>>()
    val fields = mutableListOf<Pair<String, Map<String, String>>>()
    val notifications = mutableListOf<List<Long>>()
    val outgoing = mutableMapOf<String, Long>()
    val scheduled = mutableListOf<Pair<Long, Long>>()
    val configReads = mutableListOf<Boolean>()
    val groupReads = mutableListOf<Pair<String, Boolean>>()
    init { addSource(source); groups["room"] = state("room", emptyMap()) }
    fun addSource(source: GatewayGroup) { config = config.copy(groups = config.groups + (source.id to source)); groups[source.id] = state(source.id, mapOf("applicant" to 1L)) }
    private fun state(id: String, requests: Map<String, Long>) = GatewayGroupState(id, id, setOf("bot"), setOf("admin", "bot"), requests, emptySet(), emptySet(), true, true, true, true)
    override fun now() = clock
    override fun departureAt(room: String, aci: String) = departureTime ?: clock
    override fun configuration(online: Boolean): GatewayConfiguration { configReads += online; return config }
    override fun groupOrNull(id: String, fresh: Boolean): GatewayGroupState? { groupReads += id to fresh; onGroup(id); return groups[id] }
    override fun blocklist(): Set<String>? { onBlocklist(); return blocked }
    override fun schedule(id: Long, at: Long) { scheduled += id to at }
    override fun sendState(messageId: Long) = when {
      messageId == failedMessageId -> GatewaySendState(failed = true)
      pendingReceipt -> GatewaySendState()
      else -> GatewaySendState(clock)
    }
    override fun promptTimestamp(request: GatewayRequest): Long? = if (outgoing.containsKey("${request.id}:prompt")) clock else null
    override fun replayAnswer(messageId: Long) { replayed += messageId }
    override fun send(request: GatewayRequest, key: String, template: String, fields: Map<String, String>, quoteId: Long?): Long {
      val event = "${request.id}:$key"
      return outgoing.getOrPut(event) { sends += request.id to template; this.fields += template to fields; sends.size.toLong() }
    }
    override fun notify(requests: List<GatewayRequest>, messageId: Long): Map<Long, Long> {
      notifications += requests.map { it.id }
      onNotify()
      return requests.associate { it.id to 999L }
    }
    override fun mutate(request: GatewayRequest, operation: GatewayMutation, actor: String?): GatewayMutationResult {
      onMutation(request, operation)
      mutations += request.id to operation
      val id = if (operation in setOf(GatewayMutation.ADD, GatewayMutation.CLEANUP)) request.room else request.source
      val group = groups.getValue(id)
      groups[id] = when (operation) {
        GatewayMutation.ADD -> if (invitationOnly) group.copy(invites = group.invites + request.aci, banned = group.banned - request.aci) else group.copy(members = group.members + request.aci, banned = group.banned - request.aci)
        GatewayMutation.APPROVE -> group.copy(members = group.members + request.aci, requests = group.requests - request.aci)
        GatewayMutation.DENY -> group.copy(requests = group.requests - request.aci)
        GatewayMutation.REMOVE, GatewayMutation.CLEANUP -> group.copy(members = group.members - request.aci, invites = group.invites - request.aci)
      }
      return GatewayMutationResult(operation in setOf(GatewayMutation.ADD, GatewayMutation.APPROVE), operation == GatewayMutation.APPROVE || operation == GatewayMutation.ADD && !invitationOnly)
    }
  }
}
