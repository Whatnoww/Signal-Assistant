/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.blocklist

import android.app.Application
import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.gateway.GatewayDatabase
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.assistant.gateway.SignalGatewayPlatform
import org.thoughtcrime.securesms.assistant.github.GitHubAutoReply
import org.thoughtcrime.securesms.contactshare.signalAci
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import java.util.concurrent.TimeUnit

internal object ContactBlocklistCheck {
  fun handle(context: Context, message: MmsMessageRecord, wireAci: ACI?) {
    val sender = eligibleSender(message) ?: return
    val caller = sender.aci.orElse(null)?.takeIf { it.isValid } ?: return
    GitHubAutoReply.refreshConfigurationIfDue(context)
    val config = GatewayRuntime.configuration(context) ?: return
    if (config.paused) return

    val store = GatewayDatabase.get(context.applicationContext as Application)
    val platform = SignalGatewayPlatform(context, store)
    val minutes = config.defaults.contactScanMinutes
    if (minutes > 0) {
      if (store.invocationSent(message.id)) return
      val remaining = store.reserveCooldown("contact:$caller", message.id, platform.now(), TimeUnit.MINUTES.toMillis(minutes))
      if (remaining > 0) return
    }

    // The sender supplies the ACI. Never match a name or phone number against
    // Assistant's contacts or create a recipient for the subject of a card.
    val target = message.sharedContacts.singleOrNull()?.signalAci ?: wireAci?.takeIf { it.isValid }
    val result = when {
      message.sharedContacts.size != 1 -> "contact_multiple"
      target == null -> "contact_missing_aci"
      // Share the ordinary blocklist cache across callers.
      else -> when (platform.blocklist(forceRefresh = false)?.contains(target.toString())) {
        true -> "contact_listed"
        false -> "contact_not_listed"
        null -> "contact_unavailable"
      }
    }

    val latest = SignalDatabase.messages.getMessageRecordOrNull(message.id) as? MmsMessageRecord ?: return
    val recipient = eligibleSender(latest) ?: return
    if (recipient.id != sender.id || recipient.aci.orElse(null) != caller || GatewayRuntime.paused(context)) return
    val status = platform.template(result)
    val reply = if (minutes > 0) {
      val wait = platform.template("contact_wait", mapOf("minutes" to GatewayText(minutes.toString())))
      joinReplies(listOf(status, wait))
    } else status
    try {
      platform.sendOnce("contact:${message.id}", 0, "contact", recipient, reply, quoteId = message.id, invocation = message.id)
    } catch (e: Exception) {
      store.releaseCooldown(message.id)
      throw e
    }
  }

  private fun eligibleSender(message: MmsMessageRecord): Recipient? {
    if (!SignalStore.account.isPrimaryDevice || message.isOutgoing || message.isRemoteDelete || message.isEditMessage || message.latestRevisionId != null) return null
    if (message.sharedContacts.isEmpty() || message.storyType.isStory || message.parentStoryId != null || message.quote != null || message.isViewOnce) return null
    val chat = SignalDatabase.threads.getRecipientForThreadId(message.threadId)?.fresh() ?: return null
    return chat.takeIf { it.isIndividual && it.id == message.fromRecipient.id && !it.isBlocked && !it.isHidden && !it.isSelf }
  }
}
