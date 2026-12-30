# Signal Assistant Gateway

Gateway reviews native Group V2 join requests in a persistent room. Identity is
always the applicant ACI. Each source request has a durable generation and stable
number; one applicant can have several requests in the same room. One new plain
text answer satisfies the prompts already issued for that batch whose minimum
response length it meets. A later prompt requires another answer. Applicants get
a waiting message. Current reviewers in the room receive the detailed completion
notice even when admin mentions are off.

## Configuration

Merge [gateway.template.xml](gateway.template.xml) into the private commands XML.
It is an example, not a replacement for the existing command catalogue. Replace
its group-ID/link placeholders and keep a single canonical configuration entry
per group ID. Add the nested `<gateway>` block below the existing source fields.
The template starts each source disabled and administrative source actions off.

### Review modes

A current source admin sets the mode **in the source group**. The setting lives
in that source’s `<gateway><mode>` field. Only `1` and `2` are valid. Each source
controls its own requests even when several sources share one Gateway room.

| Source command | Who may use `!approve` and `!deny` in the room |
| --- | --- |
| `!gateway mode 1` | Only admins of the selected source. This is the default when `mode` is absent. |
| `!gateway mode 2` | Admins of the selected source and all current admins of its Gateway room. |

Both modes require `admin=1` and current bot permissions to change source
membership. Room admins gain no source configuration rights in mode 2. Source
admins can decide in the room without being room admins. If one answer covers
requests with different permissions, Assistant sends separate review summaries
so room-only reviewers receive details only for sources that opted in.
Notifications and reminders recheck recipient eligibility before sending.

Use a native Signal mention in `!approve @user [number]` or
`!deny @user [number]`. You can also reply directly to the applicant's
message in this room with `!approve [number]` or `!deny [number]`. This works
even when Signal displays `@Unknown`. Assistant verifies the author against
its local copy of the message. Leave out the mention when replying.
Include the displayed number if the applicant has multiple open requests
in this room, for example `!approve 2`. Either decision can precede an answer.
Switching back to mode 1 withdraws room-only access even for queued decisions.

### Group visibility and settings

For a source that should not be published, put `<silent>1</silent>` beside its
normal group fields, outside `<gateway>`. It can live in the normal `!groups`
configuration and still use the same Gateway commands, permissions, timers and
review workflow. Its name and link are omitted from public replies, it is not
counted, and categories containing only silent groups are hidden. An invite link
may be omitted for a silent group. Absent `<silent>` or `<silent>0</silent>` keeps
the existing public behavior. Private status replies label it `[silent]`.
Deploy the updated app before adding silent entries to the normal list: older
builds ignore this flag. Existing XML cache/refresh timing still applies. The
older `<gateway><privategroups>` container remains supported and private.

Silent groups are excluded from the general known-membership summary in Gateway
messages, as private room records already are. An actual request to a silent
source still names that source in its configured review room; administrators need
that context to decide the request. Keep one canonical group entry per ID.

Keep exactly one universal `<commands><gateway>` section. It contains defaults,
response templates, scoped help, emergency pause and private room policies. A
room already in the public/source list uses that entry; otherwise Gateway creates
its policy under `<gateway><privategroups>`. Private room records are excluded
from public group listings and known-membership announcements. `deletemedia`
belongs to the destination room's own policy, even when several sources use it.
A referenced lobby does not need an entry in the public group list: its
administrator can run `!gateway deletemedia enable` in that lobby to create the
private room policy when absent. Use the verb `enable`, not `enabled`. There is
currently no silence command; `<silent>1</silent>` is the XML visibility option.

Missing booleans are disabled. Omit timing overrides to inherit universal values.
Initial defaults are unanswered reminder 72 hours, unanswered removal 96 hours,
admission/invitation wait 96 hours, administrator reminder 12 hours and automatic
denial 72 hours after a qualifying answer. DM scan cooldown is 15 minutes. Group
scans and [contact checks by DM](../commands/README.md#checking-a-shared-contact)
each default to zero. Set `<contactminutes>` under `<defaults><scancooldowns>`
to limit contact checks per sender independently of `!scan`.
Each reminder must precede its corresponding deadline.
Durations are snapshotted per request; changing configuration does not shorten an
existing applicant's allotted time.

Source admins can configure review periods with `!gateway adminreminder <hours|default>`
and `!gateway autodeny <hours|default>`. XML uses `adminreminderhours` and
`autodenyhours` in universal defaults or a source's `<gateway>`. Both accept whole
hours from 1 to 87600. Omitting overrides inherits the defaults.

Once Assistant accepts a qualifying answer, a durable `reviewAt` clock starts.
One `administrator_reminder` quotes that answer, includes native decision commands,
and goes only to that source's current reviewers in the room. `mentionadmins`
controls mentions independently of delivery. Subsequent applicant messages do
not reset the timer. At the automatic-denial deadline, Gateway atomically claims
a denial only if the request is still awaiting a decision, then revalidates the
native request and bot permissions. A manual approval already claimed wins.
Separate-source requests are denied; same-group provisional members are removed.
`review_timeout` distinguishes this outcome from unanswered screening.

With `admin=0`, the review ends locally at the deadline with a manual-action
notice; the native request stays pending. Temporary bot permission loss preserves
the automatic-denial claim and retries after 15 minutes or a group-state event.
Both review timers freeze during pauses and survive restarts. Older waiting
reviews without a stored review clock receive a full window on first recovery,
so upgrading cannot immediately deny an old backlog. The new messages have
fallback text for older XML; update scoped source help to display the commands.

### Admin help

Send `!gateway` or `!gateway help` as a group admin to receive status and a
private command guide. The guide describes the source settings, room controls,
review commands, group ID lookup and scan. The source status shows its mode.
Room status summarizes linked sources by mode. Both commands use the
`!gateway` trigger and its `<response>` for the private message layout.

```xml
<response>
  <text>{gateway_status}<br/><br/>{gateway_help}</text>
</response>
```

Move or omit either placeholder to rearrange the reply. `{gateway_help}`
includes the enabled command descriptions from `<gateway><help>` that the
caller can see. Keep restricted descriptions in their scoped help sections.
For a status-only response, use `<text>{gateway_status}</text>`.

Edit the messages under `<gateway><responses>` to change the status wording.
The [template](gateway.template.xml) lists the available fields in each message.

| Message ID | When Assistant uses it |
| --- | --- |
| `gateway_status` | Wraps the combined status. Its `{gateway_status}` field holds the applicable sections below. |
| `gateway_status_source` | Shows the source settings, mode, minimum answer length and effective review timers. |
| `gateway_status_room` | Shows media deletion and isolation in the review room. |
| `gateway_status_linked_source`, `gateway_status_linked_sources` | Shows the count for a mode with one or several active linked sources. |
| `gateway_status_manual` | Counts active linked sources requiring manual decisions. |
| `gateway_status_unconfigured` | Provides setup instructions for a group without a policy or linked sources. |
| `gateway_status_enabled`, `gateway_status_disabled`, `gateway_status_silent`, `gateway_status_no_destination` | Supply the labels for settings, silent groups and missing destinations. |
| `gateway_status_mode_1`, `gateway_status_mode_2` | Supply the mode descriptions in source and room summaries. |

Use `<i>{mode_description}</i>` inside a source or linked-source message to
italicize only the mode description. Formatting survives substitution into the
final DM. Leave formatting tags outside CDATA.

Older XML with the original `Gateway controls` response keeps the existing
status and guide. Missing status messages use the previous wording. To customize
an existing deployment, copy the new status messages, the `!gateway` response
and any updated help sections from the template.

The `blocklist-admin` help section is restricted to current administrators of
the [configured blocklist group](../../README.md#adding-people-to-the-blocklist-group).
They can use `!blocklist add admin @user` or `!blocklist add @user` in any shared
Signal V2 group. The first requires a mention and adds or promotes an admin
without posting their ACI or reporting them. The second reports the person's
ACI immediately, even if they never accept the invitation. For an ordinary
addition, admins can also reply to the person's
message with `!blocklist add`, even after they leave or are removed.

The `group-aci` help section describes [`!aci @user`](../commands/README.md#looking-up-a-group-members-aci).
Only current admins of the group where the command was sent receive the result.

The `group-cleanup` help section covers [group-wide and targeted cleanup](../commands/README.md#group-cleanup).
Replying with `!cleanup` targets the message author. If they have already
left or been removed, Assistant only requests deletion of eligible messages.
The `group-blocklist-cleanup` section appears for current group admins when
both `!cleanup` and `!blocklist` are active. Send `!blocklist cleanup` on its
own to remove listed members and request deletion of listed accounts' eligible
messages from the last 48 hours in this group, including former members' posts.
Gateway treats removals through either cleanup command as manual admin actions.
Removing someone from a lobby this way leaves separate source join requests alone.

The exact command-family triggers `!gateway`, `!question`, `!groupid`, `!approve`, `!deny`, `!blocklist`, `!aci`, `!cleanup` and
`!scan` remain XML enable/disable switches. Arguments are handled separately;
unrelated command matching stays exact. Keep public help wording public: replace
old static privileged-command listings with the scoped XML help sections.
Approval and denial help are separate so disabling one family hides that command.
Group `!help` first posts the public response, then sends edits only to the viewers
authorized for each set of additional commands. Eligible admins see review
commands even with no pending requests. Additional pages keep the same restricted
audience and leave the first edit intact. The owner receives a final edit
when present in the group. Different administrator roles can require separate
recipient batches. Every restricted edit targets the original public timestamp,
so a viewer need not have received another role's intermediate edit. DM help keeps
its existing caller-specific response. Configuration confirmations name the
accepted setting and show its old and new values privately.

Owner help lists every implemented `!admin` control: command and emergency
toggles, category creation, Gateway throttle, group status, autoupdate and list
addition/movement. The XML `owner` section contains controls usable in both DM
and groups; `owner-group` contains controls that require the current group and
appears only in the owner's group edit. Neither section is visible to ordinary
group administrators. Existing uploaded XML must replace its abbreviated
`owner` section and add `owner-group` from the template to display the complete
catalogue. App updates do not overwrite configured help wording.

Gateway XML writes use two spaces per nesting level and put structural settings
on separate lines. Authored spam text, response formatting and inline spaces are
preserved.

In the Gateway room, current room administrators can use
`!gateway deletemedia enable` and `!gateway deletemedia disable`. These controls
appear in scoped help and the private `!gateway` status reply before source
processing is enabled. Status also shows the effective room media policy.
Source administrators must use those commands in the destination room and hold
its current administrator role; source administration alone is insufficient.

### Request discovery

Native group-state updates still trigger intake immediately after commit. As a
fallback for quiet groups, one persistent background job refreshes enabled source
groups and other locally known groups administered by the bot from Signal every
30 seconds between passes. Other groups retain the existing ACI-Blocklist checks;
they do not acquire Gateway screening merely by being polled. Configure the universal
default with `<joinpollseconds>30</joinpollseconds>` under `<gateway><defaults>`;
`0` disables the fallback, and enabled intervals range from 15 to 3600 seconds.
An omitted value uses 30 seconds. Paused/throttled sources and rooms are skipped.
This is a target cadence: network latency, Android background scheduling and
server backoff can delay a pass, so it is not a hard real-time guarantee.

The fallback uses Signal's incremental group refresh. For a complete local group it
requests changes starting at the next revision and sends the current endorsement
expiration. An empty response with no renewed endorsements avoids a full snapshot
and per-member database writes. Signal handles missing state and endorsement renewal.
The worker checks the committed pending applicants after each refresh, including
empty responses, so it can recover a missed intake. Only enabled sources with
pending applicants need review lookups. Discovery does not force a blocklist
download. Decisions still check permissions online and approval forces a fresh
blocklist check.

Discovery uses the accepted XML and respects the shared freshness window for
manual changes. Each pass logs counts for checked groups, native pending requests
and newly discovered reviews. One persistent JobManager worker schedules the next
pass independently of immediate Gateway work.
Native group-lock contention retries Gateway commands/work after one second;
network failures keep the existing longer retry. Intake bursts are coalesced.

Gateway configuration, status and group IDs are sent by DM. The scoped transport
does not add/remove contacts, hide recipients or enable profile sharing for a
noncontact. Existing contacts retain their state. No routine group acknowledgement
is sent. Owner access continues to require the configured `ADMIN_ACI`; ordinary
group administrator status never grants owner access.

## Membership and permission semantics

The bot must be a current administrator of the Gateway room, and applicants must
be allowed to post there. Announcement-only rooms cannot support screening. For
source administrative actions the source's `admin` option and the bot's actual
current administrator role must both permit the action. With `admin=0`, outcomes
requiring source mutation remain manual; local expiration does not claim that a
native request was denied. ACI reporting groups cannot be Gateway destinations.
An explicit manual `admin=0` edit in same-group mode suspends that mode rather
than falling back to a previously cached `admin=1` policy. Removing an active
source's configuration or changing its destination directly in XML pauses its
existing reviews; configuration commands reject destination changes while active.

An eligible reviewer can approve or deny an active request at any stage,
including before Gateway admission, before the question is sent, or before the
applicant replies. A qualifying answer triggers the automatic review notice. Every approval still
requires current human and bot permissions, source `admin=1`, current request
state and the ACI-Blocklist check. A blocklist match causes denial instead of
approval. If human authorization disappears, restore the previous screening
stage without creating a reply or a successful-screening notification.

Direct addition uses native Group V2 credentials when available and otherwise may
create an invitation. Screening starts only after full membership is confirmed.
Native addition automatically clears the applicant's internal room ban, including
bans left by previous manual removals. No admission override command is needed.
Existing ban-blocked reviews resume only for the same pending source request;
current permissions, pause state and the ACI-Blocklist are rechecked.
Gateway denials/removals do not ban people or add them to the ACI-Blocklist. Cleanup removes only bot-created room membership, and
only after every active request using it has finished. Preexisting members remain.

In same-group mode, admission consumes the native join request and gives ordinary
full membership before screening. Approval confirms the local review; denial,
blocklist rejection, unanswered expiration and administrator review expiration
remove that provisional member.
Approval makes membership permanent, including when another source still uses
this room. A bot-initiated removal from such a shared room also ends its remaining reviews
without mutating their other source requests. Signal provides no quarantine role.

An applicant leaving Gateway, including a departure whose actor cannot be
established, fails screening and claims denial for their active source reviews.
Source `admin=0`, pause/throttle and current bot permissions remain authoritative;
when denial cannot be performed, the audit describes the remaining manual action.
An administrator removal established from authenticated Group V2 change history
still ends reviews locally without source membership changes. A snapshot alone
does not prove a human removal. The old native request generation remains
suppressed. A proven new request can start again.
Bot cleanup and source-decision removals carry durable correlation state. If a
restart leaves an interrupted admission with neither membership nor invitation,
Gateway ends that uncertain attempt locally and leaves the source request alone.
It does not guess whether admission failed or someone subsequently removed them.

With `deletemedia` enabled, Assistant requests deletion of active applicants'
media and messages containing links. A link anywhere in the applicant's own
text triggers deletion of the whole message, even without a preview. That
message cannot answer a screening question. With `deletemedia` disabled, a
plain URL without a preview counts as ordinary text. Native link previews
never pass screening, even without thumbnails.

Only the applicant's own text counts. A message can quote the prompt or
another message, including one with a link or media. Quoted content alone,
media, captions, edits, reactions and commands do not pass screening.
Signal's long-text transport attachment counts as text. Administrator
deletion depends on Signal's permissions and deletion window. Failed
deletion does not remove an applicant.

The source command `!gateway minresponsechars <0–4096|default>` controls minimum
non-whitespace Unicode characters per answer. The template default is 20; older
XML without a value keeps the previous behavior (0). Short replies repeat the
question at most once every 30 seconds without extending the original deadline.
They never count toward another short reply's length.

Assistant ignores `!groups`, directory aliases and numbered categories from
applicants in this room until all their reviews here have finished. This rule
also applies while they wait for a decision and is independent of isolation.
It leaves other members' public directory replies visible to the room.

With `!gateway isolateusers enable`, Assistant sends screening replies to the
applicant, room admins and admins of the request's source group who are in
the room. Every page uses the same recipient list. Leaving the room or losing
an admin role can remove a recipient. A promotion or a change to isolation
cannot expand a queued reply's audience. After an applicant leaves, eligible
admins still receive the outcome. Assistant skips notices with no recipients.
It waits for an isolated outcome to send or fail before removing an applicant
it added to a separate lobby.

The unanswered reminder repeats the screening question. Put `{spamtext}` in
`spam_reminder` to choose where it appears. Older templates get the question
at the end. The waiting-for-review reply quotes the applicant's answer.
If Signal skips the applicant during the initial question send, an admin's
copy alone cannot start the screening timer.

An applicant can use `!question` in the room to repeat their open questions.
Copy the `!question` command from the template into existing XML to enable it.
Room admins can use `!gateway resend @user` with a native Signal mention.
Source admins in the room can repeat questions for their own sources. This
uses the `!gateway` switch and leaves decision permissions unchanged.

Read receipts never trigger a resend. Both commands use fresh timestamps and
the room's current isolation settings. They preserve the original question
when available. If disappearing messages have removed it, Assistant uses the
currently configured question.
Repeats leave both the answer and the original deadlines in place. They stop
when the review is paused, resolved or expired, or the applicant leaves.

Review notifications go to all eligible reviewers, including those whose
mentions are disabled. An applicant
mention inside an approval example gives no access to the review. A blocklist
warning addresses the other group members. The person it mentions is excluded.

For active applicants' messages, isolation sends targeted admin deletes to
other non-admin members. The author, Assistant and room/source admins retain
their copies. Recipients are
capped when queued and rechecked before each attempt. Deletes are not synced to
Assistant's linked devices and cannot be replayed through the native resend log.
When `deletemedia` is enabled, Assistant requests deletion of media and
messages containing links for everyone. This is best effort
moderation after delivery: it cannot prevent previews, screenshots, modified
clients ignoring deletes, or direct messages. It is not a confidentiality boundary.

## Jobs, races and storage

Incoming processing only classifies events and enqueues immutable identifiers.
Configuration publication, scans, permissions, mutations, replies and timers run
on the existing bounded JobManager workers. Gateway command work has its own
queues, so GitHub writes do not occupy the ordinary cached-reply queue. Work for
a room is serialized; SQL version/phase comparisons also protect decisions from
other command/event queues. Timer jobs have separate queues and enqueue immediate
work when due, so a delayed reminder cannot hold up an approval.
An in-flight admission cannot overwrite a later administrative decision. Pending
spam prompts and screening/review reminders retain minimal cancellation markers until native
transport consumes them, even after completed request tracking is pruned.
At most two expensive Gateway workers run together; busy work yields without
blocking a worker thread. Network retries use separate wakeups so they cannot
hold the room queue ahead of a manual departure or another request.

Replies, departures and existing-review continuations take priority over new
admissions within the same serialized room queue. Confirmed admissions send the
spam prompt in the same worker pass. Room updates do not rediscover every source;
source discovery schedules intake only for new or unfinished admissions, and
unchanged waiting reviews are not woken by unrelated membership updates.

Receipt confirmation, ordinary waiting and display work use committed native group
state and the accepted XML snapshot without online refreshes. Gateway configuration
is parsed once per published XML revision. Native group conversion is reused only
within a worker and only while the entire local group snapshot is unchanged.
Membership mutations and elapsed screening deadlines still revalidate current
state online; permission/conflict guards and approval blocklist checks remain in
place. The poller reads requesting members without building membership sets
for every group. It looks up each pending applicant by source, ACI and generation
using the existing request index.

The separate SQLCipher file is `signal-assistant-gateway.db`, schema version 5.
The version 1 migration adds a durable audience table without changing reviews.
Schema version 3 also stores directory-command routing and the per-room public
reply allowance shared by all senders. Set its rolling window globally with
`<groupreplycooldownminutes>` under `<commands><gateway><defaults>`: five minutes
when omitted, whole minutes from 1 to 1440, or `0` to disable throttling. There are
no per-group overrides; each group has its own two-reply counter. Changes apply
to new invocations against the retained history; retries keep their original route.
Once the public allowance runs out, Assistant queues the directory by DM and
reacts with 📩 on the original command. A retry preserves an existing reaction.
The old group acknowledgement template is unused. Link refreshes edit the DM.
Routing metadata expires after one day; no message bodies are stored there.
Version 4 records the reporting group and ACI for pending command invitations.
Version 5 tracks whether Assistant queued the announcement and confirmed the
list entry separately. Acceptance retries only unfinished work. Invitations
from version 4 start with both steps pending. Acceptance or cancellation
clears the record.
Upgrades preserve existing reviews and audiences.
There are no Gateway tables or migrations in Signal's primary database. Tracking
holds active work, session ownership, pending transport metadata, cooldowns and
minimal suppression markers. Completed transport records are compacted; finished
requests are pruned when native-generation suppression and cleanup are no longer
needed. Internal request IDs use SQLite AUTOINCREMENT and are never recycled.
Displayed numbers start at 1 separately for each applicant in each Gateway room.
They remain stable while any of that applicant's reviews are active, including
after a higher-numbered request finishes or the process restarts. The next session
starts at 1 after all those reviews finish. Existing active reviews from older
builds retain their already-posted numbers until that session finishes. A command
received before a review was created cannot act on it after a number is reused.
Gateway chat messages provide the human audit trail rather than a permanent local
ledger. No XML or main Signal database migration is needed for these counters.

Every privileged mutation refreshes relevant native state and checks current
human/bot roles, configuration and target applicability. Native conflict retries
run the guard again. An approval forces a blocklist check before admission, using
the last valid cache if the download fails. Missing blocklist/XML cache pauses the
operation. Membership/permission failures never fall back to stale authorization.
Unknown remote results are reconciled before another operation is attempted.

Unanswered grace periods start on successful native prompt sending, after every page sends.
Administrator review periods start when Assistant accepts a qualifying answer.
Send receipts, pending answer identifiers and job state survive process restart.
Deadline jobs revalidate current state when they run; network/OS availability can
delay execution. Owner throttle silently pauses all Gateway work for that group.
Emergency `!admin disable all` pauses Assistant automation except the existing
ACI-Blocklist reporting path; `!admin enable all` remains available for recovery.
Pauses freeze remaining time. Queued Assistant sends and Gateway media deletes
check pause state again on their transport workers. An operation already accepted
by the remote service cannot be retroactively cancelled.

DM scans aggregate all locally known groups the caller administers, reserve one
per-ACI cooldown, send cached results, then force one shared online blocklist
refresh. Later native membership-read retries do not repeat that blocklist
download. Refreshed results are rebuilt with current authorization and edited only
while the original replies remain eligible. Group scans preserve the previous
cache-first, forced-refresh, native-mention and pagination behavior.

Group scan results and refreshed pages are delivered only to their administrator
audience. Restricted replies persist an initial recipient cap and recheck current
roles immediately before transport; losing a role can shrink an audience, and an
empty audience never becomes a broadcast. Native sender-key fanout is used where
eligible, with Signal's normal individual-send fallback, including one-recipient
owner edits. The group sender key remains shared group cryptographic state; this
controls delivery rather than creating a separate private conversation. Audience
metadata stays in Gateway's separate audience table while the native message
exists, even after a review is pruned; no Signal database schema migration is introduced.

The old global mark-all-conversations-read hook has been removed from successful
group and individual sends. In the supplied log, the sender-key transmission
completed in roughly 0.7 seconds while post-send cleanup occupied several more
seconds, including a 3.6-second update that marked zero messages. No replacement
read-all job or Signal database query/index change is used. Sending alone updates
last-seen metadata; it does not guarantee that earlier incoming messages become read.

### Diagnosing memory growth

During regular polling, look for `MemoryTracker` entries containing
`Reachable/eligible` in the debug log. At the default cadence these appear about
every five minutes. Each ratio counts objects still reachable among samples
aged 2–15 minutes whose disposable markers were collected. For example,
`replacedLists=0/8` means all eight eligible conversation lists were released.
A `0/0` reading means there were no eligible samples. A consistently high ratio
can help narrow a heap investigation. It does not establish a leak.

The sampler keeps at most 15 weak references per category plus their markers.
It logs only counts and heap usage, never message text, names or account IDs.
It does not force garbage collection or create heap dumps.

When persistent logging stalls, the pending queue keeps the newest 4,096 entries
and reports any overflow when writes resume. Crash reporting has a two-second
deadline. Out-of-memory errors go directly to Android, so an exhausted process
may leave no final crash entry in Signal's own log.

## Code map and verification

The [Assistant code map](../assistant.md) covers command routing, configuration,
persistent jobs and test commands. In the [Gateway package](../../app/src/main/java/org/thoughtcrime/securesms/assistant/gateway),
`GatewayEngine` handles admission, departures and cleanup. It dispatches
screening prompts and replies to `GatewayScreening` and administrator
notifications and decisions to `GatewayReview`. `GatewayRequest` calculates
deadlines and `GatewayStore` records transitions in a separate encrypted
database. `GatewayRuntime` and `SignalGatewayPlatform` connect that workflow
to Signal. Native group actions remain in `groups/GatewayGroupActions.java`.

Run the focused Gateway tests alongside the existing Assistant, blocklist,
Group V2 processor and incoming-message regressions. The tests cover shared and
same-group rooms, batch generations, permission loss and retry guards, blocklist
changes, manual/external resolution, pause/throttle, contact preservation, scan
refreshes/cooldowns, native mentions, media policy, restart and competing outcomes.
Live server/device verification is still needed for admission/invitation delivery,
administrator deletion, actual network conflict/retry timing and background
scheduling under Android process and power constraints.

No repository credentials, deployment XML or FCM values are included in these
examples or changed by Gateway configuration commands.

Verified on 2026-10-28: `:Signal-Android:assemblePlayProdRelease` succeeded and the
focused unit suite passed 397 tests, with no failures, errors
or skips. `git diff --check` passed. This is build/unit validation; it does not
replace the live-device checks above.

The response-template placeholder pattern escapes both braces. Android's ICU
regex engine rejects the previous unescaped closing brace even though the host
JVM accepted it; the old and corrected patterns were checked with native ICU.
The optimized release DEX was also checked for the corrected pattern and the
absence of the invalid one. The current release build configuration produces an
unsigned APK; sign it using the installation's existing key before deployment.
