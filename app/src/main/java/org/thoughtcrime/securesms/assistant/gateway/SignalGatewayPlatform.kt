/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.assistant.gateway

import android.content.Context
import org.signal.core.models.ServiceId.ACI
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.thoughtcrime.securesms.assistant.blocklist.BlocklistCache
import org.thoughtcrime.securesms.assistant.blocklist.GroupScanCommand
import org.thoughtcrime.securesms.assistant.configuration.CommandReply
import org.thoughtcrime.securesms.assistant.configuration.CommandStyle
import org.thoughtcrime.securesms.assistant.configuration.CommandStyleRange
import org.thoughtcrime.securesms.assistant.configuration.GatewayConfiguration
import org.thoughtcrime.securesms.assistant.configuration.GatewayGroup
import org.thoughtcrime.securesms.assistant.configuration.GatewayText
import org.thoughtcrime.securesms.assistant.configuration.gatewayReply
import org.thoughtcrime.securesms.assistant.configuration.joinReplies
import org.thoughtcrime.securesms.assistant.jobs.GatewayWorkJob
import org.thoughtcrime.securesms.assistant.jobs.GitHubAutoReplyJob
import org.thoughtcrime.securesms.contactshare.quoteText
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.groups.BadGroupIdException
import org.thoughtcrime.securesms.groups.GatewayGroupActions
import org.thoughtcrime.securesms.groups.GroupAccessControl
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.GroupManager
import org.thoughtcrime.securesms.groups.v2.processing.GroupsV2StateProcessor
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.whispersystems.signalservice.api.groupsv2.findMemberByAci

internal class SignalGatewayPlatform(private val context: Context, private val store: GatewayStore) : GatewayPlatform {
  private data class Snapshot(val group: DecryptedGroup, val active: Boolean, val me: String, val state: GatewayGroupState)
  private val snapshots = mutableMapOf<String, Snapshot>()
  override fun now(): Long = System.currentTimeMillis()
  override fun configuration(online: Boolean): GatewayConfiguration? = GatewayRuntime.configuration(context, online)?.also {
    if (online && it.groups.values.any { source -> !it.isPaused(source) }) it.requireWorkflowTemplates()
  }

  /** Discovery only. Let Signal page from the committed revision and renew endorsements when needed. */
  fun pollRequests(id: String): Map<String, Long>? {
    val me = SignalStore.account.aci ?: return null
    val groupId = GroupId.parse(id).v2OrNull() ?: return null
    fun activeProperties() = SignalDatabase.groups.getGroup(groupId).orElse(null)
      ?.takeIf { it.isActive && it.hasV2GroupProperties && !it.isDeletedDataTombstone }
      ?.requireV2GroupProperties()
      ?.takeIf { !it.decryptedGroup.terminated && it.decryptedGroup.members.findMemberByAci(me).isPresent }

    val key = activeProperties()?.groupMasterKey ?: return null
    GroupManager.updateGroupFromServer(context, key, GroupsV2StateProcessor.LATEST, now())
    // Re-read even on an empty page. A native event may have committed a request or removed us.
    return activeProperties()?.decryptedGroup?.gatewayRequests()
  }

  private fun DecryptedGroup.gatewayRequests(): Map<String, Long> {
    if (requestingMembers.isEmpty()) return emptyMap()
    return buildMap(requestingMembers.size) {
      for (member in requestingMembers) {
        val aci = ACI.parseOrNull(member.aciBytes) ?: continue
        put(aci.toString(), member.timestamp)
      }
    }
  }

  override fun groupOrNull(id: String, fresh: Boolean): GatewayGroupState? {
    val me = SignalStore.account.aci?.toString() ?: return null
    val groupId = try { GroupId.parse(id).v2OrNull() } catch (_: BadGroupIdException) { null } ?: return null
    // XML can arrive before a restore, and a group can disappear during a refresh.
    fun localGroup() = SignalDatabase.groups.getGroup(groupId).filter { it.hasV2GroupProperties }.orElse(null)
    var record = localGroup() ?: return null
    if (fresh) {
      GroupManager.forceSanityUpdateFromServer(context, record.requireV2GroupProperties().groupMasterKey, now())
      record = localGroup() ?: return null
    }
    val group = record.requireV2GroupProperties().decryptedGroup
    val name = record.title ?: id
    // Reuse only conversion of an unchanged local snapshot, never a permission TTL.
    // A fresh read above always contacts Signal; conflict rebases change the snapshot.
    snapshots[id]?.takeIf { it.group == group && it.active == record.isActive && it.me == me && it.state.name == name }?.let { return it.state }
    val members = group.members.mapNotNull { ACI.parseOrNull(it.aciBytes)?.toString() }.toSet()
    val admins = group.members.filter { it.role == Member.Role.ADMINISTRATOR }.mapNotNull { ACI.parseOrNull(it.aciBytes)?.toString() }.toSet()
    val botAdmin = me in admins
    return GatewayGroupState(
      id, name, members, admins,
      group.gatewayRequests(),
      group.pendingMembers.mapNotNull { ACI.parseOrNull(it.serviceIdBytes)?.toString() }.toSet(),
      group.bannedMembers.mapNotNull { ACI.parseOrNull(it.serviceIdBytes)?.toString() }.toSet(),
      record.isActive && me in members,
      record.isActive && me in members && (!record.isAnnouncementGroup || botAdmin), botAdmin,
      botAdmin || (me in members && record.membershipAdditionAccessControl == GroupAccessControl.ALL_MEMBERS), !record.isAnnouncementGroup
    ).also { snapshots[id] = Snapshot(group, record.isActive, me, it) }
  }

  override fun blocklist(): Set<String>? = blocklist(forceRefresh = true)

  fun blocklist(forceRefresh: Boolean): Set<String>? {
    BlocklistCache.shared.get(forceRefresh)
    // A failed download retains the last valid cache. Never interpret no cache as clean.
    return BlocklistCache.shared.cached()
  }

  override fun mutate(request: GatewayRequest, operation: GatewayMutation, actor: String?): GatewayMutationResult {
    require(SignalStore.account.isPrimaryDevice) { "Gateway actions require the primary instance." }
    val config = configuration(true) ?: error("Configuration is unavailable.")
    val source = config.groups[request.source] ?: error("Source configuration is unavailable.")
    if (config.isPaused(source) || source.destination != request.room) throw GatewayPausedException()
    group(request.source, true)
    val targetId = if (operation in setOf(GatewayMutation.ADD, GatewayMutation.CLEANUP)) request.room else request.source
    val checkRoomRole = actor != null && source.allowsRoomDecisions && operation in setOf(GatewayMutation.APPROVE, GatewayMutation.DENY)
    if (targetId != request.source || checkRoomRole) group(request.room, true)
    val applicant = Recipient.externalPush(ACI.parseOrThrow(request.aci))
    val result = GatewayGroupActions.apply(context, GroupId.parseOrThrow(targetId).requireV2(), applicant, operation.name) {
      // Runs under the native group lock and again after each conflict rebase.
      val current = configuration(false) ?: error("Configuration is unavailable.")
      val policy = current.groups[request.source] ?: error("Source configuration is unavailable.")
      if (current.isPaused(policy) || policy.destination != request.room) throw GatewayPausedException()
      val latest = store.request(request.id) ?: error("Review is no longer current.")
      require(latest.generation == request.generation && (latest.active || operation == GatewayMutation.CLEANUP)) { "Review is no longer active." }
      val expected = when (operation) {
        GatewayMutation.ADD -> setOf(GatewayPhase.ADMITTING)
        GatewayMutation.APPROVE -> setOf(GatewayPhase.ADMITTING, GatewayPhase.APPROVING)
        GatewayMutation.DENY, GatewayMutation.REMOVE -> setOf(GatewayPhase.DENYING)
        GatewayMutation.CLEANUP -> setOf(GatewayPhase.FINISHED)
      }
      require(latest.phase in expected) { "The claimed operation changed." }
      if (operation == GatewayMutation.ADD || operation == GatewayMutation.APPROVE) {
        val blocked = BlocklistCache.shared.cached()
        if (blocked == null || request.aci in blocked) throw java.io.IOException("Gateway blocklist must be rechecked before admission.")
      }
      val sourceState = group(request.source, false)
      val target = group(targetId, false)
      require(target.active) { "Signal Assistant is no longer a group member." }
      if (actor != null) {
        val decision = checkRoomRole && latest.phase in setOf(GatewayPhase.APPROVING, GatewayPhase.DENYING)
        val authorized = if (decision) policy.canDecide(actor, sourceState) { group(request.room, false) } else actor in sourceState.admins
        if (!authorized) throw GatewayRoleChangedException()
      }
      if (operation in setOf(GatewayMutation.APPROVE, GatewayMutation.DENY, GatewayMutation.REMOVE)) {
        require(policy.admin && target.botAdmin) { "Source administrative permission is unavailable." }
      } else if (operation == GatewayMutation.ADD) {
        val overrideActor = latest.data.optString("admissionActor").ifBlank { null }
        if (overrideActor != null) {
          require(actor == overrideActor && actor in target.admins && target.botAdmin) { "The Gateway administrator's role changed." }
        }
        if (sourceState.requests[request.aci] != request.generation) throw java.io.IOException("The source join request changed; reconcile before retrying.")
        require(target.botAdmin && target.canAdd && target.canPost && target.applicantsCanPost && !store.session(request.room, request.aci).optBoolean("cleaning")) { "Gateway admission is unavailable." }
      } else {
        require(target.botAdmin && store.session(request.room, request.aci).optBoolean("owned")) { "Gateway cleanup is unavailable." }
        require(store.requests().none { it.room == request.room && it.aci == request.aci && it.active }) { "Other reviews still need this member." }
      }
      if (operation == GatewayMutation.APPROVE || operation == GatewayMutation.DENY) {
        if (sourceState.requests[request.aci] != request.generation) throw java.io.IOException("The native request changed; reconcile before retrying.")
      }
    }
    val member = result != null && result.addedMemberCount > 0
    return GatewayMutationResult(member || result?.invitedMembers?.contains(applicant.id) == true, member)
  }

  fun mention(aci: String): GatewayText = GatewayText("\uFFFC", listOf(Mention(Recipient.externalPush(ACI.parseOrThrow(aci)).id, 0, 1)))

  fun template(id: String, values: Map<String, GatewayText> = emptyMap()): CommandReply {
    val config = configuration(false) ?: error("Configuration is unavailable.")
    val fallback = when (id) {
      "contact_listed" -> "This contact is on the ACI-Blocklist."
      "contact_not_listed" -> "This contact is not on the ACI-Blocklist."
      "contact_missing_aci" -> "I couldn't check this contact. The card doesn't include a valid Signal account ID (ACI)."
      "contact_multiple" -> "Please share one contact at a time."
      "contact_unavailable" -> "The ACI-Blocklist is unavailable. Please try again later."
      "contact_wait" -> "You can check another contact in {minutes} min."
      "spam" -> "{applicant}: {spamtext}"
      "waiting_for_review" -> "{applicant}: thank you for answering the question for {source_name}. Please wait while the group administrators evaluate your request."
      "response_too_short" -> "{applicant}: please answer the spam question for {source_name} using at least {min_response_chars} non-whitespace characters. A yes or no answer is not enough.\n\n{spamtext}"
      "administrator_reminder" -> "{admins}\n{applicant} is still waiting for a decision on joining {source_name}. Please review their answer within {remaining_hours} hour(s).\n\n{decision_commands}"
      "review_timeout" -> "{applicant}\nGroup: {source_name}\nThe administrator review deadline passed without approval.\nResult: {confirmed_action}"
      else -> null
    }
    val text = config.messages[id] ?: fallback?.let { CommandReply(it, emptyList(), emptyList()) }
      ?: error("The Gateway response '$id' is not configured.")
    // Older XML reminders only refer to the first message, which a new member may have missed.
    val question = if (id == "spam" || id == "spam_reminder") values["spamtext"] else null
    val complete = if (question != null && "{spamtext}" !in text.text) text.copy(text = text.text + "\n\n{spamtext}") else text
    return gatewayReply(complete, values)
  }

  override fun send(request: GatewayRequest, key: String, template: String, fields: Map<String, String>, quoteId: Long?): Long? {
    val reason = fields["confirmed_result"].orEmpty()
    val response = if (template != "outcome") template else when {
      reason.startsWith("ACI-Blocklist") -> "blocklist_rejection"
      reason == "approved" -> "approval"
      reason == "denied" -> "denial"
      reason.startsWith("review_expired") -> "review_timeout"
      reason.startsWith("expired") -> "timeout"
      reason == "unplanned_gateway_departure" -> "manual_finish"
      else -> "status"
    }
    val config = configuration(false) ?: error("Configuration is unavailable.")
    val sourceName = config.groups[request.source]?.name ?: request.source
    val values = fields.mapValues { GatewayText(it.value) }.toMutableMap()
    values["applicant"] = mention(request.aci)
    values["source_name"] = GatewayText(sourceName)
    val gatewayBanned = reason == "gateway_banned; source request unchanged"
    val description = when {
      gatewayBanned -> "This review was previously stopped by the Gateway room's internal ban list. Matching pending requests now resume screening automatically after permission and ACI-Blocklist checks. No admission override command is needed."
      reason == "spam_test_failed_departure" -> "Denied: spam test failed after leaving Gateway."
      else -> reason.replace('_', ' ')
    }
    val adminReminder = response == "administrator_reminder"
    val room = if (gatewayBanned || adminReminder) group(request.room, false) else null
    val admins = if (room != null) administratorMentions(listOf(request), config, room) else GatewayText("")
    val status = if (gatewayBanned) {
      val rendered = gatewayReply(CommandReply(if (admins.text.isBlank()) description else "{admins}\n$description", emptyList(), emptyList()),
        mapOf("admins" to admins, "review_id" to GatewayText(request.id.toString())))
      GatewayText(rendered.text, rendered.mentions)
    } else GatewayText(description)
    values["admins"] = admins
    values["confirmed_action"] = if (gatewayBanned) status else GatewayText(when (reason) {
      "ACI-Blocklist" -> "Denied"
      "expired" -> "Denied after the screening deadline"
      "review_expired" -> "Denied because no administrator approved before the review deadline"
      "review_expired; source request pending; manual action required" -> "Gateway review expired; source administrative actions are disabled. The join request remains pending and requires manual action."
      "externally_resolved" -> "No longer pending; resolved or cancelled outside Gateway"
      else -> reason.replace('_', ' ')
    })
    values["operation_status"] = status
    values["gateway_status"] = status
    values["safe_reason"] = status
    values["source_requests_status"] = GatewayText("Source requests are reconciled separately.")
    val audience = if (adminReminder) {
      val source = config.groups.getValue(request.source)
      val commands = decisionCommands(request, source, includeName = false)
      values["decision_commands"] = GatewayText(commands.text, commands.mentions)
      val reviewers = source.reviewers(group(request.source, false).admins, requireNotNull(room))
        .intersect(room.members) - Recipient.self().requireAci().toString() - request.aci
      GatewayAudience(reviewers, setOf("screening-review"), reviews = setOf(request.id))
    } else null
    val reply = template(response, values)
    return sendOnce(outgoingKey(request, key), request.id, response, Recipient.externalGroupExact(GroupId.parseOrThrow(request.room)), reply, quoteId, audience = audience).firstOrNull()
  }

  /** Use a new outgoing event, preserving the original wording, inline mentions and formatting. */
  fun resendQuestion(request: GatewayRequest, commandId: Long) {
    val ids = store.questionPages(request)
    val room = Recipient.externalGroupExact(GroupId.parseOrThrow(request.room))
    val pages = ids.mapNotNull { id ->
      val original = SignalDatabase.messages.getOutgoingMessageOrNull(id) ?: return@mapNotNull null
      if (original.threadRecipient.id != room.id || original.body.isBlank()) return@mapNotNull null
      val styles = original.bodyRanges?.ranges.orEmpty().mapNotNull styleRange@{ range ->
        val style = CommandStyle.entries.find { it.name == range.style?.name } ?: return@styleRange null
        CommandStyleRange(style, range.start, range.length)
      }
      CommandReply(original.body, styles, emptyList(), original.mentions)
    }
    val key = outgoingKey(request, "question:$commandId")
    if (pages.size != ids.size) {
      // Disappearing messages can expire before an applicant asks for the question.
      val config = configuration(false) ?: return
      val source = config.groups[request.source] ?: return
      val reply = template("spam", mapOf("applicant" to mention(request.aci), "source_name" to GatewayText(source.name),
        "spamtext" to GatewayText(source.spamText ?: config.defaults.spamText)))
      sendOnce(key, request.id, "spam_resend", room, reply)
    } else {
      sendPagesOnce(key, request.id, "spam_resend", room, pages)
    }
  }

  private fun decisionCommands(request: GatewayRequest, source: GatewayGroup, includeName: Boolean): CommandReply {
    val heading = if (includeName) "{name}\n" else ""
    return gatewayReply(CommandReply("${heading}!approve {applicant} {number}\n!deny {applicant} {number}", emptyList(), emptyList()),
      mapOf("name" to GatewayText(source.name), "applicant" to mention(request.aci), "number" to GatewayText(request.number.toString())))
  }

  override fun notify(requests: List<GatewayRequest>, messageId: Long): Map<Long, Long> {
    val first = requests.first()
    val config = configuration(false) ?: error("Configuration is unavailable.")
    val room = group(first.room, false)
    require(room.canPost)
    val sources = config.reviewSources(first.room).associateBy { it.id }
    val all = store.requests().filter { it.room == first.room && it.aci == first.aci && it.phase == GatewayPhase.WAITING_FOR_DECISION && it.source in sources }
    // The full-member index avoids retaining every directory group's decrypted
    // snapshot just to check the applicant's membership.
    val applicant = Recipient.externalPush(ACI.parseOrThrow(first.aci)).id
    val known = config.groups.values.filter { it.publiclyListed }.filter { policy ->
      val id = runCatching { GroupId.parse(policy.id).v2OrNull() }.getOrNull() ?: return@filter false
      SignalDatabase.groups.isCurrentMember(id, applicant)
    }.joinToString("\n") { "• ${it.name}" }
    // Keep the existing shared source-admin summary. A delegated summary must
    // never contain a source that did not opt into room decisions.
    val notifications = mutableMapOf<Long, Long>()
    for ((delegated, reviews) in all.groupBy { sources.getValue(it.source).allowsRoomDecisions }) {
      val ids = reviews.map { it.id }.toSet()
      val newlyAnswered = requests.filter { it.id in ids }
      if (newlyAnswered.isEmpty()) continue
      val commands = joinReplies(reviews.map { decisionCommands(it, sources.getValue(it.source), includeName = true) })
      val reply = template("administrator_notification", mapOf(
        "applicant" to mention(first.aci), "admins" to administratorMentions(newlyAnswered, config, room),
        "requested_groups" to GatewayText(reviews.joinToString("\n") { "${it.number} → ${sources.getValue(it.source).name}" }),
        "known_memberships" to GatewayText(known.ifBlank { "No memberships in the configured group set are known." }),
        "decision_commands" to GatewayText(commands.text, commands.mentions)
      ))
      val admins = reviews.flatMap { sources.getValue(it.source).reviewers(group(it.source, false).admins, room) }.toSet()
        .intersect(room.members) - Recipient.self().requireAci().toString() - first.aci
      val key = "review-batch:${first.room}:${first.aci}:$messageId" + if (delegated) ":delegated" else ""
      val notification = sendOnce(key, newlyAnswered.first().id, "administrator_notification",
        Recipient.externalGroupExact(GroupId.parseOrThrow(first.room)), reply, messageId,
        audience = GatewayAudience(admins, setOf("screening-review"), reviews = ids)).first()
      newlyAnswered.forEach { notifications[it.id] = notification }
    }
    return notifications
  }

  private fun administratorMentions(requests: List<GatewayRequest>, config: GatewayConfiguration, room: GatewayGroupState): GatewayText {
    val ping = requests.flatMap { request ->
      val source = config.groups[request.source]
      if (source?.mentionAdmins == true && !config.isPaused(source)) source.reviewers(group(request.source, false).admins, room) else emptySet()
    }.toSet().intersect(room.members) - Recipient.self().requireAci().toString() - requests.first().aci
    return GatewayText(ping.joinToString(" ") { "\uFFFC" }, ping.mapIndexed { index, aci -> Mention(Recipient.externalPush(ACI.parseOrThrow(aci)).id, index * 2, 1) })
  }

  fun sendOnce(key: String, requestId: Long, kind: String, recipient: Recipient, reply: CommandReply, quoteId: Long? = null, invocation: Long = 0, audience: GatewayAudience? = null, messageToEdit: Long = 0, paginate: Boolean = true, sentAt: Long? = null): List<Long> {
    val pages = if (paginate) GroupScanCommand.pages(reply) else listOf(reply)
    return sendPagesOnce(key, requestId, kind, recipient, pages, quoteId, invocation, audience, messageToEdit, sentAt)
  }

  private fun sendPagesOnce(key: String, requestId: Long, kind: String, recipient: Recipient, pages: List<CommandReply>, quoteId: Long? = null, invocation: Long = 0, audience: GatewayAudience? = null, messageToEdit: Long = 0, sentAt: Long? = null): List<Long> {
    require(!recipient.isBlocked && !recipient.isHidden && !recipient.isSelf)
    val room = if (recipient.isGroup) group(recipient.requireGroupId().toString(), false) else null
    require(room == null || room.canPost)
    // Keep explicit audiences (reviews, scans, lookups and alerts) independent of mentions.
    // Select once across all pages so a continuation without a mention stays private.
    val recipients = if (audience == null && room != null && (requestId != 0L || pages.any { it.mentions.isNotEmpty() }) &&
      requireNotNull(configuration(false)).groups[room.id]?.isolateUsers == true) {
      val request = store.request(requestId)
      val source = request?.source?.takeIf { it != room.id }?.let { activeGroup(it, false) }
      GatewayAudience.isolated(room, pages.flatMap { it.mentions }, request?.aci, source).also {
        // An applicant may already have left. Without a human admin there is nobody to notify.
        if (it.acis.isEmpty()) return emptyList()
      }
    } else audience
    return pages.mapIndexed { index, page ->
      val pageKey = "$key:$index"
      val existing = store.outgoing(pageKey)
      val timestamp = existing?.second ?: (sentAt?.takeIf { index == 0 } ?: GitHubAutoReplyJob.nextSentTimeMillis()).also { store.reserveOutgoing(pageKey, requestId, kind, it, invocation) }
      val recovered = if (existing?.first != null && existing.first != 0L) SignalDatabase.messages.getMessageRecordOrNull(existing.first) else SignalDatabase.messages.getMessageFor(timestamp, Recipient.self().id)
      if (existing != null && existing.first != 0L && recovered == null) return@mapIndexed existing.first
      if (recovered != null) {
        require(recovered.toRecipient.id == recipient.id) { "Outgoing identity collision." }
        store.outgoingInserted(pageKey, recovered.id)
        return@mapIndexed recovered.id
      }
      if (!recipient.isGroup) store.preserveContact(recipient.id.toLong(), timestamp)
      val quote = if (index == 0) quoteId?.let { SignalDatabase.messages.getMessageRecordOrNull(it) }?.let {
        // Contact cards normally have no body. Signal drops a quote without text or an attachment.
        val contact = (it as? MmsMessageRecord)?.sharedContacts?.firstOrNull()
        val text = contact?.quoteText(context) ?: it.body
        val mentions = if (contact == null) SignalDatabase.mentions.getMentionsForMessage(it.id) else emptyList()
        QuoteModel(it.dateSent, it.fromRecipient.id, text, QuoteMissingState.None, null, mentions, QuoteModel.Type.NORMAL, null)
      } else null
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
      // Only the first page edits the public help message. Continuations must
      // retain the same restricted recipients without replacing that edit.
      val continuation = index > 0 && messageToEdit != 0L
      requireNotNull(GitHubAutoReplyJob.sendReply(context, page, recipient, threadId, timestamp = timestamp, quote = quote,
        audience = if (continuation) recipients?.copy(rootTimestamp = 0) else recipients, messageToEdit = if (continuation) 0 else messageToEdit))
      val inserted = requireNotNull(SignalDatabase.messages.getMessageFor(timestamp, Recipient.self().id))
      store.outgoingInserted(pageKey, inserted.id)
      inserted.id
    }
  }

  override fun sendState(messageId: Long): GatewaySendState {
    val pages = store.outgoingEvent(messageId)
    if (pages.size > 1) {
      val states = pages.map { sendPageState(it.second) }
      return GatewaySendState(if (states.all { it.sentAt != null }) states.maxOf { it.sentAt!! } else null, states.any { it.failed })
    }
    return sendPageState(messageId)
  }

  private fun sendPageState(messageId: Long): GatewaySendState {
    val message = SignalDatabase.messages.getMessageRecordOrNull(messageId) ?: return GatewaySendState(failed = true)
    if (message.isFailed || message.isRemoteDelete) return GatewaySendState(failed = true)
    if (message.isPending) return GatewaySendState()
    // Copies to administrators cannot start an applicant's timeout. Signal records a
    // successful group send even if it had to skip an individual recipient.
    val outgoing = store.outgoingRequest(message.dateSent)
    if (outgoing?.second == "spam") {
      val request = store.request(outgoing.first) ?: return GatewaySendState(failed = true)
      val applicant = Recipient.externalPush(ACI.parseOrThrow(request.aci)).id
      val receipt = SignalDatabase.groupReceipts.getGroupReceiptInfo(messageId).firstOrNull { it.recipientId == applicant }
      if (receipt == null || receipt.status == GroupReceiptTable.STATUS_SKIPPED || receipt.status == GroupReceiptTable.STATUS_FAILED) {
        return GatewaySendState(failed = true)
      }
    }
    val confirmed = store.confirmedAt(messageId)
    // Recover a crash between Signal's send commit and our separate receipt commit.
    if (confirmed == null) store.confirmOutgoing(message.dateSent, now())
    return GatewaySendState(confirmed ?: store.confirmedAt(messageId) ?: message.dateSent)
  }

  override fun schedule(id: Long, at: Long) {
    val request = store.request(id) ?: return
    AppDependencies.jobManager.add(GatewayWorkJob.at(id, request.room, at, request.phase != GatewayPhase.INTAKE))
  }
  override fun cleaned(room: String) { GatewayRuntime.groupChanged(room, emptyList()) }
  override fun manualDeparture(room: String, aci: String) = GatewayRuntime.manualDeparture(room, aci)
  override fun departureAt(room: String, aci: String) = GatewayRuntime.departureAt(room, aci)
  private fun outgoingKey(request: GatewayRequest, key: String): String {
    val attempt = request.data.optLong("screeningAttempt")
    return "review:${request.id}:$key" + if (attempt == 0L) "" else ":attempt:$attempt"
  }

  override fun promptTimestamp(request: GatewayRequest): Long? = store.outgoing("${outgoingKey(request, "prompt")}:0")?.second
  override fun replayAnswer(messageId: Long) {
    val room = SignalDatabase.messages.getMessageRecordOrNull(messageId)?.let { SignalDatabase.threads.getRecipientForThreadId(it.threadId)?.groupId?.orElse(null)?.toString() }.orEmpty()
    AppDependencies.jobManager.add(GatewayWorkJob(messageId, true, room))
  }
}
