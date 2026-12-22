/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.jobs

import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.groups.GroupChangeBusyException
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.assistant.commands.CommandController
import org.thoughtcrime.securesms.assistant.commands.CommandRoute
import org.thoughtcrime.securesms.assistant.commands.GroupCommand
import org.thoughtcrime.securesms.assistant.gateway.GatewayRuntime
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.jobs.BaseJob
import org.thoughtcrime.securesms.transport.RetryLaterException
import org.thoughtcrime.securesms.util.hasSharedContact
import java.util.concurrent.TimeUnit

/** Isolates slow configuration/DM work from the ordinary cache-first command queue. */
class GatewayCommandJob private constructor(
  parameters: Parameters,
  private val messageId: Long,
  private val wireContactAci: ACI?,
  private val requiresQuote: Boolean
) : BaseJob(parameters) {
  constructor(messageId: Long, wireContactAci: ACI? = null, requiresQuote: Boolean = false) : this(
    Parameters.Builder()
      .setQueue("$KEY:$messageId")
      .addConstraint(NetworkConstraint.KEY)
      .setMaxAttempts(Parameters.UNLIMITED)
      .setLifespan(TimeUnit.HOURS.toMillis(1))
      .build(),
    messageId,
    wireContactAci,
    requiresQuote
  )

  override fun getFactoryKey() = KEY

  override fun serialize(): ByteArray? = JsonJobData.Builder().putLong("message", messageId).apply {
    if (wireContactAci != null) putString("contact_aci", wireContactAci.toString())
    if (requiresQuote) putBoolean("requires_quote", true)
  }.serialize()

  override fun onRun() {
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId)
    val fast = message != null && !message.hasSharedContact() && CommandRoute.match(message.body)?.usesFastPath == true
    if (!fast && !GatewayRuntime.acquireWork()) throw RetryLaterException()
    try {
      // Dropping a malformed or deleted quote must never turn a targeted !cleanup into a group-wide cleanup.
      if (requiresQuote && (message !is MmsMessageRecord || message.quote == null || !GroupCommand.replyCandidate(message.body))) return
      if (message != null && !CommandController.handle(context, message, wireContactAci)) {
        AppDependencies.jobManager.add(GitHubAutoReplyJob(messageId))
      }
    } finally {
      if (!fast) GatewayRuntime.releaseWork()
      GatewayRuntime.releaseUnsentInvocation(context, messageId)
    }
  }

  override fun onShouldRetry(e: Exception) = e is RetryLaterException || e is GroupChangeBusyException
  override fun getNextRunAttemptBackoff(pastAttemptCount: Int, exception: Exception): Long =
    if (exception is GroupChangeBusyException) 1_000 else super.getNextRunAttemptBackoff(pastAttemptCount, exception)

  override fun onFailure() { Log.w(Log.tag(GatewayCommandJob::class), "Gateway command could not be completed.") }

  class Factory : Job.Factory<GatewayCommandJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): GatewayCommandJob {
      val data = JsonJobData.deserialize(serializedData)
      return GatewayCommandJob(
        parameters,
        data.getLong("message"),
        ACI.parseOrNull(data.getStringOrDefault("contact_aci", null)),
        data.getBooleanOrDefault("requires_quote", false)
      )
    }
  }
  companion object { const val KEY = "GatewayCommandJob" }
}
