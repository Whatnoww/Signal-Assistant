/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.jobs

import org.thoughtcrime.securesms.jobmanager.Job

/** The queue persists these keys across app upgrades, independently of the Kotlin package names. */
internal object AssistantJobs {
  @JvmStatic
  fun factories(): Map<String, Job.Factory<*>> = mapOf(
    GatewayCommandJob.KEY to GatewayCommandJob.Factory(),
    GatewayDmScanRefreshJob.KEY to GatewayDmScanRefreshJob.Factory(),
    GatewayHelpJob.KEY to GatewayHelpJob.Factory(),
    GatewayIsolationDeleteJob.KEY to GatewayIsolationDeleteJob.Factory(),
    GatewayRequestPollJob.KEY to GatewayRequestPollJob.Factory(),
    GatewayWorkJob.KEY to GatewayWorkJob.Factory(),
    GitHubAutoReplyJob.KEY to GitHubAutoReplyJob.Factory(),
    GitHubAutoReplyRefreshJob.KEY to GitHubAutoReplyRefreshJob.Factory()
  )
}
