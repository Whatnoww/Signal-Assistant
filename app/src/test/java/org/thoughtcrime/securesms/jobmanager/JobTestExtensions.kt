/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.jobmanager

/** Read the package-private deadline configuration from tests outside the job manager. */
internal val Job.lifespanMillis: Long get() = parameters.lifespan
