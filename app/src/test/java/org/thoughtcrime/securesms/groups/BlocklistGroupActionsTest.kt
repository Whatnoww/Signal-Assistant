/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.groups

import android.app.Application
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId.ACI
import org.signal.libsignal.zkgroup.ServerSecretParams
import org.signal.libsignal.zkgroup.profiles.ClientZkProfileOperations
import org.signal.libsignal.zkgroup.profiles.ExpiringProfileKeyCredential
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.libsignal.zkgroup.profiles.ServerZkProfileOperations
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.GroupTestingUtils.TestGroupInfo
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class BlocklistGroupActionsTest {
  @get:Rule val recipients = RecipientTestRule()

  @Test fun `a failed profile lookup retries a shared group key without overwriting an existing key`() {
    val target = Recipient.resolved(recipients.createRecipient("Target"))
    val original = target.profileKey!!
    val shared = ByteArray(32) { 5 }
    sharedGroup(target, shared)
    val attempts = mutableListOf<ByteArray>()
    val candidate = BlocklistGroupActions.candidate(target) { aci, key ->
      assertEquals(target.requireAci(), aci)
      attempts += key.serialize()
      if (attempts.size == 1) throw IOException("Profile lookup failed")
      credential(aci, key)
    }

    assertTrue(candidate.hasValidProfileKeyCredential())
    assertEquals(2, attempts.size)
    assertArrayEquals(original, attempts.first())
    assertArrayEquals(shared, attempts.last())
    assertArrayEquals(original, target.fresh().profileKey)
  }

  @Test fun `a missing key is filled only from a shared group after the credential succeeds`() {
    val id = recipients.createRecipient("Target")
    val target = Recipient.resolved(id)
    val shared = ByteArray(32) { 8 }
    sharedGroup(target, shared)
    SignalDatabase.recipients.clearProfileKeyData(id)
    val candidate = BlocklistGroupActions.candidate(target.fresh(), ::credential)
    assertTrue(candidate.hasValidProfileKeyCredential())
    assertArrayEquals(shared, target.fresh().profileKey)
    assertTrue(BlocklistGroupActions.candidate(target.fresh()) { _, _ -> error("Should reuse the credential") }.hasValidProfileKeyCredential())
  }

  @Test fun `duplicate and inactive group keys are skipped before falling back to an ordinary invitation`() {
    val target = Recipient.resolved(recipients.createRecipient("Target"))
    repeat(2) { sharedGroup(target, ByteArray(32) { 3 }) }
    val inactive = sharedGroup(target, ByteArray(32) { 9 })
    SignalDatabase.groups.setMember(inactive.groupId, false)
    val keys = mutableListOf<ByteArray>()
    val candidate = BlocklistGroupActions.candidate(target) { _, key -> keys += key.serialize(); null }
    assertFalse(candidate.expiringProfileKeyCredential.isPresent)
    assertEquals(2, keys.size)
    assertArrayEquals(ByteArray(32) { 3 }, keys.last())
  }

  @Test fun `admin addition never falls back to an ordinary invitation when there is no profile`() {
    val target = Recipient.resolved(recipients.createRecipient("Target"))
    val group = recipients.createGroup()
    SignalDatabase.recipients.clearProfileKeyData(target.id)
    assertThrows(BlocklistGroupActions.AdminProfileUnavailableException::class.java) {
      BlocklistGroupActions.apply(RuntimeEnvironment.getApplication(), group.groupId, target.fresh(), BlocklistGroupActions.Action.ADD, true) {
        error("No group change should be attempted")
      }
    }
  }

  private fun sharedGroup(target: Recipient, key: ByteArray): TestGroupInfo {
    val group = recipients.createGroup(target.id, recipients.createRecipient("Other"))
    val current = SignalDatabase.groups.requireGroup(group.groupId).requireV2GroupProperties().decryptedGroup
    val members = current.members.map {
      it.copy(profileKey = (if (it.aciBytes == target.requireAci().toByteString()) key else ByteArray(32) { 1 }).toByteString())
    }
    SignalDatabase.groups.update(group.groupId, current.copy(members = members), null)
    return group
  }

  private fun credential(aci: ACI, key: ProfileKey): ExpiringProfileKeyCredential {
    val server = ServerSecretParams.generate()
    val client = ClientZkProfileOperations(server.publicParams)
    val request = client.createProfileKeyCredentialRequestContext(aci.libSignalAci, key)
    val expires = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.DAYS)
    val response = ServerZkProfileOperations(server).issueExpiringProfileKeyCredential(request.request, aci.libSignalAci, key.getCommitment(aci.libSignalAci), expires)
    return client.receiveExpiringProfileKeyCredential(request, response)
  }
}
