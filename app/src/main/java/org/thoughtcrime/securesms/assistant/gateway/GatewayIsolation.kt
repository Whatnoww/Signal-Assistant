/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.app.Application
import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.MessageConstraintsUtil

/** Recipient selection only. Deletes are best effort after the original group delivery. */
internal object GatewayIsolation {
  fun targets(context: Context, messageId: Long, fresh: Boolean): Set<RecipientId> {
    if (!SignalStore.account.isPrimaryDevice || !SignalStore.account.isRegistered) return emptySet()
    val config = GatewayRuntime.configuration(context, fresh) ?: return emptySet()
    if (config.paused) return emptySet()
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return emptySet()
    if (message.isOutgoing || message.isRemoteDelete || message.isUpdate || message.fromRecipient.isSelf) return emptySet()
    val room = SignalDatabase.threads.getRecipientForThreadId(message.threadId)?.groupId?.orElse(null)?.toString() ?: return emptySet()
    if (config.groups[room]?.isolateUsers != true || config.groups[room]?.throttle == true) return emptySet()
    val aci = message.fromRecipient.aci.orElse(null)?.toString() ?: return emptySet()
    val store = GatewayDatabase.get(context.applicationContext as Application)
    if (store.requests().none { it.room == room && it.aci == aci && it.active &&
        config.groups[it.source]?.let { source -> !config.isPaused(source) && source.destination == room } == true }) return emptySet()
    val platform = SignalGatewayPlatform(context, store)
    val state = platform.group(room, fresh)
    if (!state.active || !state.botAdmin || aci !in state.members ||
      !MessageConstraintsUtil.isValidAdminDeleteSend(listOf(message), platform.now(), true)) return emptySet()
    // Source administrators may review applicants without being room administrators.
    val admins = state.admins + config.groups.values.filter { it.destination == room }.flatMap {
      if (it.id == room) state.admins else platform.group(it.id, fresh).admins
    }
    if (aci in admins) return emptySet()
    return (state.members - admins - aci - Recipient.self().requireAci().toString())
      .map { Recipient.externalPush(ACI.parseOrThrow(it)).id }.toSet()
  }
}
