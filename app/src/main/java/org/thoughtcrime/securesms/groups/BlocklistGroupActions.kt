/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.groups

import android.content.Context
import okio.ByteString.Companion.toByteString
import org.signal.core.models.ServiceId.ACI
import org.signal.libsignal.zkgroup.profiles.ExpiringProfileKeyCredential
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.network.crypto.SealedSenderAccess
import org.signal.storageservice.storage.protos.groups.Member
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.api.groupsv2.GroupCandidate
import org.whispersystems.signalservice.api.profiles.SignalServiceProfile
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.api.services.ProfileService
import java.io.IOException
import java.util.Locale
import java.util.Optional

internal object BlocklistGroupActions {
  enum class Action { ADD, APPROVE, PROMOTE }

  /** Resolve credentials before taking the group lock. Recheck permissions on every native patch attempt. */
  fun apply(context: Context, groupId: GroupId.V2, target: Recipient, action: Action, admin: Boolean, guard: Runnable) {
    val role = if (admin) Member.Role.ADMINISTRATOR else Member.Role.DEFAULT
    val candidate = if (action == Action.ADD) candidate(target) else null
    if (admin && candidate != null && !candidate.hasValidProfileKeyCredential()) throw AdminProfileUnavailableException()
    GroupManagerV2(context).edit(groupId).use { editor ->
      editor.gatewayPrecondition = guard
      if (!admin) editor.blocklistCommandTarget = target.requireAci()
      when (action) {
        Action.ADD -> editor.addBlocklistMember(requireNotNull(candidate), role)
        Action.APPROVE -> editor.approveRequests(setOf(target.id), role)
        Action.PROMOTE -> editor.setMemberAdmin(target.id, true)
      }
    }
  }

  class AdminProfileUnavailableException : Exception()

  internal fun candidate(target: Recipient, fetch: (ACI, ProfileKey) -> ExpiringProfileKeyCredential? = ::fetchCredential): GroupCandidate {
    val aci = target.requireAci()
    val cached = GroupCandidate(aci, Optional.ofNullable(target.expiringProfileKeyCredential))
    if (cached.hasValidProfileKeyCredential()) return cached

    val keys = sequence {
      target.profileKey?.let { yield(it.toByteString()) }
      val self = Recipient.self().requireAci().toByteString()
      for (record in SignalDatabase.groups.getPushGroupsContainingMember(target.id)) {
        if (!record.hasV2GroupProperties || !record.isActive) continue
        val members = record.requireV2GroupProperties().decryptedGroup.members
        if (members.none { it.aciBytes == self }) continue
        members.firstOrNull { it.aciBytes == aci.toByteString() }?.let { yield(it.profileKey) }
      }
    }
    for (bytes in keys.distinct()) {
      if (bytes.size == 0) continue
      val key = ProfileKeyUtil.profileKeyOrNull(bytes.toByteArray()) ?: continue
      val credential = try { fetch(aci, key) } catch (_: IOException) { null } ?: continue
      // Group snapshots can fill gaps, but must never overwrite a key learned from its owner.
      SignalDatabase.recipients.setProfileKeyIfAbsent(target.id, key)
      SignalDatabase.recipients.setProfileKeyCredential(target.id, key, credential)
      return cached.withExpiringProfileKeyCredential(credential)
    }
    return cached.withoutExpiringProfileKeyCredential()
  }

  private fun fetchCredential(aci: ACI, key: ProfileKey): ExpiringProfileKeyCredential? {
    val response = AppDependencies.profileService.getProfile(
      SignalServiceAddress(aci), Optional.of(key), SealedSenderAccess.NONE, SignalServiceProfile.RequestType.PROFILE_AND_CREDENTIAL, Locale.getDefault()
    ).blockingGet()
    return ProfileService.ProfileResponseProcessor(response).resultOrThrow.expiringProfileKeyCredential.orElse(null)
  }
}
