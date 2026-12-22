/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.jobs

import android.content.Context
import org.json.JSONArray
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.groups.GroupChangeBusyException
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.gateway.GatewayIsolation
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.jobmanager.impl.SealedSenderConstraint
import org.thoughtcrime.securesms.jobs.BaseJob
import org.thoughtcrime.securesms.jobs.GroupSendJobHelper
import org.thoughtcrime.securesms.messages.GroupSendUtil
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.transport.RetryLaterException
import org.thoughtcrime.securesms.util.GroupUtil
import org.whispersystems.signalservice.api.crypto.ContentHint
import org.whispersystems.signalservice.api.messages.SignalServiceDataMessage
import java.util.concurrent.TimeUnit

/**
 * Deletes only other members' copies. Never changes the original message, receipt rows,
 * identity failures or linked-device history. The persisted recipient set can only shrink.
 */
class GatewayIsolationDeleteJob private constructor(
  parameters: Parameters,
  private val messageId: Long,
  private val remaining: MutableSet<Long>,
  private val timestamp: Long
) : BaseJob(parameters) {
  override fun getFactoryKey() = KEY
  override fun serialize(): ByteArray? = JsonJobData.Builder().putLong("message", messageId).putLong("timestamp", timestamp)
    .putString("recipients", JSONArray(remaining.toList()).toString()).serialize()

  override fun onRun() {
    val allowed = GatewayIsolation.targets(context, messageId, fresh = true).map { it.toLong() }.toSet()
    remaining.retainAll(allowed)
    if (remaining.isEmpty()) return
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return
    val groupId = SignalDatabase.threads.getRecipientForThreadId(message.threadId)?.groupId?.orElse(null)?.requireV2() ?: return
    val recipients = RecipientUtil.getEligibleForSending(remaining.map { Recipient.resolved(RecipientId.from(it)) })
    remaining.retainAll(recipients.map { it.id.toLong() }.toSet())
    if (remaining.isEmpty()) return

    val builder = SignalServiceDataMessage.newBuilder().withTimestamp(timestamp)
      .withRecipientScopedAdminDelete(SignalServiceDataMessage.AdminDelete(message.fromRecipient.requireAci(), message.dateSent))
    GroupUtil.setDataMessageGroupContext(context, builder, groupId)
    // No resend-log entry: a later decrypt-error resend must not bypass current admin checks.
    val results = GroupSendUtil.sendUnresendableDataMessage(context, groupId, recipients, false, ContentHint.IMPLICIT, builder.build(), true, null)
    val result = GroupSendJobHelper.getCompletedSends(recipients, results)
    remaining.removeAll(result.completed.map { it.id.toLong() }.toSet())
    if (result.identityMismatch.isNotEmpty() || result.skipped.isNotEmpty()) {
      Log.w(KEY, "Some applicant-copy deletions could not be delivered.")
    }
    if (remaining.isNotEmpty()) throw RetryLaterException()
  }

  override fun onShouldRetry(e: Exception) = e is java.io.IOException || e is RetryLaterException || e is GroupChangeBusyException
  override fun getNextRunAttemptBackoff(pastAttemptCount: Int, exception: Exception) = 5000L
  override fun onFailure() { Log.w(KEY, "Applicant-copy deletion could not be completed.") }

  class Factory : Job.Factory<GatewayIsolationDeleteJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): GatewayIsolationDeleteJob {
      val data = JsonJobData.deserialize(serializedData)
      val ids = JSONArray(data.getString("recipients"))
      return GatewayIsolationDeleteJob(parameters, data.getLong("message"),
        (0 until ids.length()).map { ids.getLong(it) }.toMutableSet(), data.getLong("timestamp"))
    }
  }

  companion object {
    const val KEY = "GatewayIsolationDeleteJob"
    fun create(context: Context, messageId: Long): GatewayIsolationDeleteJob? {
      val targets = GatewayIsolation.targets(context, messageId, fresh = false)
      if (targets.isEmpty()) return null
      val parameters = Parameters.Builder().setQueue("$KEY:$messageId").setMaxInstancesForQueue(1)
        .addConstraint(NetworkConstraint.KEY).addConstraint(SealedSenderConstraint.KEY)
        .setLifespan(TimeUnit.DAYS.toMillis(1)).setMaxAttempts(Parameters.UNLIMITED).build()
      return GatewayIsolationDeleteJob(parameters, messageId, targets.map { it.toLong() }.toMutableSet(), GitHubAutoReplyJob.nextSentTimeMillis())
    }
  }
}
