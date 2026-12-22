/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.jobs

import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantJobsTest {
  @Test fun `persisted job keys resolve to their original factories after an upgrade`() {
    val expected = mapOf(
      "GatewayCommandJob" to GatewayCommandJob.Factory::class.java,
      "GatewayDmScanRefreshJob" to GatewayDmScanRefreshJob.Factory::class.java,
      "GatewayHelpJob" to GatewayHelpJob.Factory::class.java,
      "GatewayIsolationDeleteJob" to GatewayIsolationDeleteJob.Factory::class.java,
      "GatewayRequestPollJob" to GatewayRequestPollJob.Factory::class.java,
      "GatewayWorkJob" to GatewayWorkJob.Factory::class.java,
      "GitHubAutoReplyJob" to GitHubAutoReplyJob.Factory::class.java,
      "GitHubAutoReplyRefreshJob" to GitHubAutoReplyRefreshJob.Factory::class.java
    )
    val factories = AssistantJobs.factories()
    expected.forEach { (key, type) -> assertEquals(key, type, factories.getValue(key).javaClass) }
  }
}
