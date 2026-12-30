# Signal Assistant 

Signal Assistant is a fork of Signal Android with some quality of life enhancements from Signal-JW that benefit auto-reply bots, besides a spam reporting feature. 0 guarantee's.
DO NOT USE THIS AS YOUR PERSONAL CLIENT YOUR SECURITY IS EXPLICITLY REDUCED.

## Current features

- Basically all from Signal-JW including the most important websocket force options and preventing arbitrary group adds.
- Spam reporting based off of a blocklist: https://github.com/Whatnoww/ACI-Blocklist
- Automatic spam reports for ordinary members joining the blocklist group.
- Will now not notify for messages that don't contain ! so there's less overhead.
- Gateway screening for group join requests, with shared review rooms, configurable questions, reminders and administrator decisions.
- ACI-Blocklist scans in groups and DM, with native mentions and background refreshes.
- [Contact checks by DM](docs/commands/README.md#checking-a-shared-contact) for anyone who shares a Signal contact card, including noncontacts.
- [Group cleanup](docs/commands/README.md#group-cleanup) for unregistered accounts, group bans, blocklisted accounts and messages from former members.

For development, see the [Assistant code map and test commands](docs/assistant.md).

## ACI reporting groups

A group administrator can send `!groupid` to get its full
Signal Group V2 ID. Set either or both IDs in the project's untracked
`local.properties`, then rebuild the app.

```properties
ACI_ANNOUNCEMENT_GROUP=
ACI_BLOCKLIST_REPORT_GROUP=
```

- `ACI_ANNOUNCEMENT_GROUP` receives the name and ACI of each new member.
- `ACI_BLOCKLIST_REPORT_GROUP` receives the name and ACI of each new **ordinary
  member**. Assistant also submits their ACI to the GitHub blocklist using
  `GITHUB_TOKEN`. Admin additions and promotions are silent.

Leave a setting blank or omit it to disable that role. Neither configured group
can be selected as a Gateway destination.

### Adding people to the blocklist group

Give Assistant admin rights in the blocklist group. A current admin of that
group can use either command in any shared Signal V2 group, including an
unlisted group. Select a current member with Signal's mention picker. To add
an ordinary member, reply to their message with `!blocklist add` even if they
have since left or been removed from the group where they posted.
Assistant confirms the result by DM.

| Command | Result in the configured blocklist group |
| --- | --- |
| `!blocklist add admin @user` | Adds or promotes an admin without posting their ACI or submitting a spam report. Existing list entries stay unchanged. |
| `!blocklist add @user` | Clears this person's internal ban in the blocklist group if needed, then adds, approves or invites them. Existing admins are exempt. |

For an ordinary addition, the DM includes the person's ACI-Blocklist status
before the request, or says that the check failed. Assistant still tries to
add them if they are already listed. It posts their name and ACI in the
blocklist group and submits the ACI immediately, even if they never join.
Acceptance only retries unfinished work. A manual Signal invitation still
triggers a report when the person joins.

When GitHub confirms a **new** entry from an ordinary command, Assistant
posts `!!! User @user has been added to the blocklist!!!` in each active
Signal V2 group it shares with that person where it can post, except the
blocklist group. The message uses a Signal mention. Only the other members
receive it, even in an isolated Gateway room. Manual joins, admin additions,
duplicate entries and failed reports produce no cross-group warning.

Use the admin form **before** adding a new admin. Adding someone as an ordinary
member first triggers a spam report that a later promotion cannot undo.
Assistant tries the person's profile key and keys from shared groups. If it
cannot add an admin directly, it sends no ordinary invitation. Ask the person
to share their profile and retry, or have them request to join and use the
admin command to approve the request.

Copy the `!blocklist` command and the `blocklist-admin` help section from
[`gateway.template.xml`](docs/gateway/gateway.template.xml) into the deployed
commands XML. Both forms share the `!blocklist` switch.

## Gateway

Gateway reviews pending Signal Group V2 join requests. The **source group** is
the group an applicant wants to join. The **Gateway room** (or lobby) is where
the applicant answers a question and administrators review the request. Several
source groups can share one lobby. A source can also use itself as the lobby,
with the different admission behavior explained below.

Applicants are identified by ACI. A normal text answer, including a reply quoting
another message, completes screening only for outstanding questions whose minimum
answer length it meets. Applicants are asked to wait while administrators evaluate
their request. The answer is not automatically judged for correctness.
Source admins can approve or deny a request **before or after the applicant
answers**. Mode 2 also lets Gateway room admins make either decision for that
source. Passing screening never automatically approves a source-group request.

If the question is missing, send **`!question`** in the Gateway room. A room
admin or the relevant source admin can also use **`!gateway resend @user`**
with Signal's mention picker. Both commands work while the applicant is
answering or waiting for review. Each repeat is a new message with the same
visibility rules. It keeps the original answer and deadlines. Read receipts
never trigger a resend.

While an applicant has an open review, Assistant ignores their `!groups`
requests in that lobby, including aliases and numbered categories. This applies
even when isolation is off and lasts until the applicant's last review in that
lobby ends. Other groups and direct chats keep their usual access rules.

Each group chat can receive two public `!groups` / `!group` directory replies
within a rolling window, shared by all senders in that group. Configure its length
globally with `<groupreplycooldownminutes>5</groupreplycooldownminutes>` under
`<commands><gateway><defaults>`. The default is five minutes; `0` disables throttling,
and positive values accept whole minutes up to 1440. Every group uses this setting
with its own counter.
Configured aliases and numbered category requests share that allowance. For
further requests, Assistant queues the directory by DM and reacts with 📩 on
the original group message. The reaction indicates that Assistant queued the
DM. It does not confirm delivery to the recipient’s device.
Private responses do not accept the sender as a contact or enable profile sharing.
They do not extend the window; public slots reopen as the earlier commands age
past the configured duration. Link-refresh edits stay in the original reply's chat.
The allowance survives restarts. The reaction needs no XML response template.
Unrelated commands retain their normal delivery behavior.

### Quick setup for group administrators (non-owners)

You do not need Assistant owner access to configure Gateway for a group you
administer. The source group must already be registered with Signal Assistant;
if `!gateway` says it is not configured, ask an Assistant owner to register it.

1. **Prepare a Gateway room.** Add Signal Assistant to both your source group and
   the screening room, and make it an administrator in both. Allow applicants to
   send messages in the room. In the source's Signal invite-link settings, enable
   administrator approval so join requests require screening.
2. **Get the room's ID.** In the Gateway room, an administrator sends
   `!groupid`. Assistant sends the ID privately.
3. **Configure your source group.** Send each line below as a separate message
   inside the group people are requesting to join. Replace the ID and question:

   ```text
   !gateway group <screening-group-ID>
   !gateway admin enable
   !gateway mentionadmins enable
   !gateway spamtext Please tell us why you would like to join.
   !gateway minresponsechars 20
   !gateway adminreminder 12
   !gateway autodeny 72
   !gateway enable
   ```

4. **Choose who can review requests.** Leave the default mode 1 for source
   admins only. To let all admins of the linked room approve and deny requests
   for this source, send `!gateway mode 2` in the source group.
5. **Check the setup.** Send `!gateway` or `!gateway help` in the source group.
   Assistant sends the current mode, settings and a short command guide by DM.

Applicants will be added to the Gateway room and asked your question. After
they submit a qualifying answer, they receive a waiting message. The reviewers
in that room receive the completion notice, known memberships and `!approve` /
`!deny` commands. These notices remain private to those reviewers even when
`mentionadmins` is disabled. Mention the applicant or reply to their message
with `!approve` or `!deny`. Include the displayed number if they have multiple
open requests. Admins receive one private reminder 12 hours after a qualifying
answer. Without approval, the request is automatically denied after 72 hours.
Change these periods with the commands above in the source group, or use
`default` to inherit the universal settings.

Gateway automatically adds or invites applicants for screening even if a previous
removal put them on the room's internal ban list. The native addition clears that
applicant's room ban. No admission override command is needed. The ACI-Blocklist
still applies, and joining the source group still requires administrator approval.
Existing reviews stopped by a room ban resume automatically while their original
source join request remains pending.

### Initial setup

**Moving to a new device?** Keep `GITHUB_TOKEN_COMMANDS` and `RESPONSE_XML`
configured. Gateway waits for Signal registration and skips groups that are
missing on the device. Once Signal restores the groups, Gateway can pick them
up on the next group update, poll or app restart.

1. Configure the private commands XML and its GitHub read/write access using the
   [auto-reply setup instructions](docs/commands/README.md). `RESPONSE_XML` points
   to that file; `GITHUB_TOKEN_COMMANDS` authorizes configuration updates.
   `ADMIN_ACI` identifies the owner. Keep credentials in untracked
   `local.properties`, outside published XML.
2. Merge the universal `<gateway>` section, command-family entries and scoped
   help from [gateway.template.xml](docs/gateway/gateway.template.xml) into your
   existing `<commands>` document. Keep existing commands and custom responses.
   Replace the example IDs; keep one canonical group entry per Group V2 ID.
3. Add Signal Assistant to both groups. Make it a Signal administrator in the
   lobby, with permission to add applicants and send messages. Applicants must
   also be allowed to send messages there. Enable join-request approval in the
   source's Signal invite-link settings so there are pending requests to review.
4. Add the source's real Group V2 ID and nested Gateway settings to the XML.
   A current group administrator can use `!groupid` in either group to receive
   its ID privately. A source needs a configuration entry even if it is unlisted.
5. In the source group, send `!gateway group <lobbyGroupID>`. For automatic source
   membership actions, make the bot a Signal administrator in the source and send
   `!gateway admin enable`. To leave source membership actions to humans, use
   `!gateway admin disable` and a separate lobby.
6. Send `!gateway enable` in the source. The bot validates current permissions.
   Use `!gateway` to inspect status. In the lobby, optionally send
   `!gateway deletemedia enable`; media deletion starts disabled.

For example, a source entry can start with:

```xml
<group>
  <groupid>__signal_group__v2__!SOURCE_GROUP_ID_HEX</groupid>
  <description>Example source</description>
  <autoupdate>1</autoupdate>
  <link>https://signal.group/#SOURCE_INVITE</link>
  <outdated>0</outdated>
  <silent>0</silent>
  <gateway>
    <enabled>0</enabled>
    <groupid>__signal_group__v2__!LOBBY_GROUP_ID_HEX</groupid>
    <admin>0</admin>
    <mode>1</mode>
    <spamtext>Please tell us briefly why you would like to join this group.</spamtext>
    <deletemedia>0</deletemedia>
    <mentionadmins>1</mentionadmins>
    <throttle>0</throttle>
  </gateway>
</group>
```

Replace the placeholders before use. `<autoupdate>` manages the listed invite
link; it does not enable Gateway. The source's `<deletemedia>` value only governs
media if this group itself serves as a lobby. For a separate lobby, configure
that lobby's own policy.

An unlisted source can use `<silent>1</silent>` beside its normal group fields,
outside `<gateway>`. It still works normally with Gateway, but its name and link
are excluded from public `!groups` listings and general known-membership summaries.
Its actual requests still identify the source in the review room. A silent entry
can omit the public invite link. There is no silence command; change the XML.
Private entries under `<commands><gateway><privategroups>` are also supported.
A referenced lobby need not be in the public list: its `deletemedia` command
creates a private room policy when necessary.

### Source and lobby settings

All Gateway booleans use `0` for off and `1` for on. **An omitted boolean is off**;
the template's explicit values are not automatically supplied to existing groups.

| Field inside a group's `<gateway>` | Default / template value | Meaning |
| --- | --- | --- |
| `enabled` | Off (`0`) | Process pending requests for this source. |
| `groupid` | No implicit destination | Persistent lobby's Group V2 ID. Several sources may share it. |
| `admin` | Off (`0`) | Allow Gateway to change membership/requests in this source, subject to actual Signal permissions. |
| `mode` | `1` | Choose which admins may approve or deny requests to this source. Accepts only `1` or `2`. |
| `spamtext` | Inherit universal question when omitted | Source-specific question. The bot prepends a native applicant mention. |
| `minresponsechars` | Inherit universal value | Minimum non-whitespace Unicode characters in an answer, 0–4096. Zero disables the length check. |
| `isolateusers` | Off (`0`) | Send screening replies to the applicant and admins in the lobby. Delete active applicants’ messages from other non-admin members after delivery. |
| `deletemedia` | Off (`0`) | Delete active applicants' media and messages containing links, even without previews. The destination room's value governs a shared lobby. |
| `mentionadmins` | Off when omitted. Source template sets `1`. | Mention eligible reviewers in screening notifications and review reminders. |
| `throttle` | Off (`0`) | Owner-controlled silent pause of all Gateway functionality for this group. This also pauses sources using a throttled lobby. |
| `reminderhours` | Inherit universal value | Per-source unanswered-screening reminder period. |
| `removalhours` | Inherit universal value | Per-source unanswered-screening expiration period. |
| `adminreminderhours` | Inherit universal value | Reminder to reviewers after a qualifying screening answer. |
| `autodenyhours` | Inherit universal value | Automatic denial deadline after a qualifying screening answer without approval. |
| `admissionhours` | Inherit universal value | Time allowed for lobby membership/invitation acceptance before screening starts. XML only; no admission-hours command. |

The lobby's own `enabled=0` does not stop other sources using it as their lobby;
that flag controls requests **to the lobby itself as a source**. Its room media
policy and owner throttle still apply.

### Who can approve or deny

Only a current **source group admin** can change the review mode. Send the
command in the group the applicant wants to join. Assistant confirms the old
and new modes privately. Each source chooses independently, even when several
sources share one room.

| Command in the source group | Who can use `!approve` and `!deny` in the linked room |
| --- | --- |
| `!gateway mode 1` (default) | Current source admins in the room. They need no room admin role. |
| `!gateway mode 2` | Current source admins in the room **and** all current room admins, including those who have no role in the source. |

Both modes require source actions (`admin=1`) and Assistant's actual Signal
permissions for decisions. Mode 2 grants no source configuration rights.
If the source and room are the same group, both modes have the same reviewers.
Assistant rechecks the mode and admin roles before acting on queued decisions.

### Source administrative actions

`admin` is permission granted by configuration. It does **not** promote/demote the
bot in Signal, and it does not change which humans are group administrators.

| Behavior | `admin=0` — adminless source | `admin=1` — source actions enabled |
| --- | --- | --- |
| Add/invite applicant to a separate lobby, ask questions, remind and notify | Supported; bot must still administer the lobby. | Supported. |
| `!approve` / `!deny` source request | A human must act in Signal's source-group interface. | Assistant checks the review mode and current admin roles before acting. |
| ACI-Blocklist match at intake | Record rejection/manual action required; do not admit for normal screening or change the native source request. | Deny the native request and record the outcome when authorized. |
| Unanswered timeout, administrator review timeout or failed screening after a departure | Finish locally with manual source action required; leave the native request unchanged. | Deny the applicable source request when authorized. |
| Same-group screening | Unavailable; processing is suspended. | Supported with provisional admission as described below. |

Even if the bot is a Signal administrator in the source, `admin=0` forbids these
source mutations. Conversely, `admin=1` cannot bypass missing Signal permissions.
Before an action, the bot refreshes relevant group state and checks current human
and bot roles, request state and configuration. Losing permission prevents the
action; the audit does not claim a denial or approval that did not happen.
Lobby cleanup remains available in adminless mode for membership the bot created
there, once no active reviews remain.

Approval rechecks the ACI-Blocklist. A newly blocklisted applicant is denied
instead of approved. Blocklist downloads use the last valid cache on failure;
without a valid blocklist or XML cache, affected processing waits. Stale cached
permissions never authorize a membership change. A Gateway denial does not ban
the applicant or report them to the ACI-Blocklist.

### Administrator commands

Use the exact verbs `enable` and `disable`, not `enabled` or `disabled`.
`<...>` denotes an argument to replace. Run source configuration commands in
the source group as a **current administrator of that source**. Detailed Gateway
configuration/status replies arrive by DM, including the accepted setting's old
and new values. Existing contact state is preserved; there is no routine public
acknowledgement.

| Source-group command | Effect |
| --- | --- |
| `!gateway` / `!gateway help` | Get a private status report and a description of each enabled admin command. In the lobby, room admins also see how many active sources use each mode. |
| `!gateway enable` / `!gateway disable` | Start or pause screening for this source. Enabling validates current mode and permissions. |
| `!gateway group <groupID>` | Set the lobby. Resolve active reviews before changing the destination. |
| `!gateway admin enable` / `!gateway admin disable` | Allow/disallow source membership actions. Disable same-group screening before turning these actions off. |
| `!gateway mode 1` / `!gateway mode 2` | Restrict decisions to source admins or include Gateway room admins. Only a source admin can set this in the source group. |
| `!gateway mentionadmins enable` / `!gateway mentionadmins disable` | Enable/disable this source's post-answer administrator mentions. |
| `!gateway minresponsechars <characters>` / `!gateway minresponsechars default` | Require 0–4096 non-whitespace characters, or inherit the universal default. Short answers repeat the question without extending the deadline. |
| `!gateway spamtext <text>` | Set this source's question. Multiline text is supported. Remove its XML override to inherit the universal question; there is no spamtext-reset command. |
| `!gateway reminder <hours>` / `!gateway reminder default` | Set a source reminder override, or remove it to inherit the universal value. |
| `!gateway removal <hours>` / `!gateway removal default` | Set a source expiration override, or remove it to inherit the universal value. |
| `!gateway adminreminder <hours>` / `!gateway adminreminder default` | Remind eligible reviewers once after a qualifying answer. Defaults to 12 hours. |
| `!gateway autodeny <hours>` / `!gateway autodeny default` | Deny an unapproved request after a qualifying answer; default 72 hours. Requires source administrative actions and current bot permissions. |

| Lobby command | Who may use it / effect |
| --- | --- |
| `!gateway isolateusers enable` / `!gateway isolateusers disable` | Current **lobby** administrators, in the lobby. Controls directed Assistant replies and deletion of applicants’ messages for all sources using the room. |
| `!gateway deletemedia enable` / `!gateway deletemedia disable` | Current **lobby** administrators can turn deletion of media and links on or off for active applicants from all sources using that room. Source administration alone does not grant this room permission. |
| `!gateway resend @user` | Repeat an applicant's open questions in this lobby. Room admins can repeat all of them. Source admins can repeat questions for their own groups. |
| `!approve @user` / `!approve @user <number>` | Approve the selected request, even before an answer. Available to source admins and, in mode 2, room admins. |
| `!deny @user` / `!deny @user <number>` | Deny the selected request without banning the applicant. The same review mode applies as for approval. |
| `!gateway admit <review-id>` | Retry screening from an old room-ban notice. Requires admin rights in both groups. Normal screening resumes automatically. |

For approval and denial, use Signal's mention picker or reply directly to the
applicant's message. For example, reply with `!deny 2` to deny their second
request. Omit the number only when the applicant has one unresolved request
in this lobby. Numbers start at 1 for each applicant in each lobby, stay
stable while reviews remain active, and reset for the next session.
Assistant checks the mode of the selected source.

| Related command | Availability / effect |
| --- | --- |
| `!groupid` | Current group administrator, in a group; sends that Group V2 ID by DM. |
| `!cleanup` sent on its own | An admin can remove unregistered members and clear this group's internal bans in one server update. Assistant sends no group update to members. The shared ACI-Blocklist stays unchanged. |
| `!cleanup @user` or `!cleanup` as a reply | Remove one member and request deletion of their eligible messages from the [last 48 hours](docs/commands/README.md#group-cleanup) in this group. If they already left or were removed, reply to their message to request deletion alone. The group's ban list stays unchanged. |
| `!blocklist cleanup` | Any current group admin can remove members on the ACI-Blocklist and request deletion of listed accounts' eligible messages from the last 48 hours in this group, including former members' posts. Assistant must be an admin. It skips itself and the caller and preserves group bans. |
| `!aci @user` | A group admin selects one current member with Signal’s mention picker. Only that group’s admins receive the username and ACI in the group chat. If the username is unavailable, Assistant uses the profile name or a native mention. |
| `!scan` in a group | Current group administrator; cached ACI-Blocklist results followed by one forced refresh and edits if changed. Results go only to current eligible group administrators within the original recipient audience. |
| `!scan` in DM | Scans locally known groups the caller currently administers, grouped by name. Noncontacts can use it. One shared blocklist refresh covers the invocation; the per-ACI cooldown is reported privately. |
| Share a contact in DM | Assistant checks the card's Signal account ID (ACI) against the ACI-Blocklist and replies privately. No command, contact approval or admin role is required. |
| `!help`, `!list`, `!command`, `!commands` | Public help first in groups, followed by restricted administrator/owner edits. DM help shows applicable caller controls. |

If Signal shows someone as `@Unknown`, use **Reply** on a message they sent
in the same group. Send only `!cleanup`, `!blocklist add`, `!approve [number]`
or `!deny [number]` without a mention. Assistant must have the original message
to verify its author. The usual admin permissions apply.

Group help lists review commands for eligible admins even between requests.
Long help continues in additional messages with the same restricted audience.
Group help and scans use native sender keys where eligible, with Signal's normal
individual-send fallback. Selective delivery does not create a separate private
conversation. The owner can receive a group help edit only when in that group.

### Universal defaults and response configuration

Keep one universal `<gateway>` directly under `<commands>`, separate from the
individual groups' `<gateway>` blocks. Its `<defaults>` section enables the
configuration model; merge the full response/help definitions from the template
as well. The following timing/cooldown defaults also apply when those fields are
omitted from an existing `<defaults>` section:

| Universal XML path, relative to `<commands><gateway>` | Initial value | Behavior |
| --- | --- | --- |
| `paused` | `0` | Global emergency pause state; the owner's all-command controls update it. |
| `defaults/minresponsechars` | Template: `20`; omitted: `0` | Minimum answer length inherited by sources. Counts Unicode code points excluding whitespace, controls and invisible formatting. |
| `defaults/spamtext` | Template: `Please tell us briefly why you would like to join this group.` | Question inherited by sources without an override. If omitted, the built-in fallback is `Please tell us briefly why you would like to join.` |
| `defaults/reminderhours` | `72` | Reminder after a successfully sent question remains unanswered. |
| `defaults/removalhours` | `96` | Expiration after a successfully sent question remains unanswered. |
| `defaults/admissionhours` | `96` | Separate admission/invitation wait before the applicant becomes a full lobby member. |
| `defaults/adminreminderhours` | `12` | One reminder to eligible reviewers after a qualifying answer. |
| `defaults/autodenyhours` | `72` | Automatic denial if no administrator approves within this period after the answer. |
| `defaults/joinpollseconds` | `30` | Background source-state discovery interval between passes; `0` disables this fallback, otherwise use 15–3600 seconds. Native group updates still trigger discovery. |
| `defaults/groupreplycooldownminutes` | `5` | Global directory-reply window for all groups, with two public replies shared by everyone in each group. Whole minutes from 0 to 1440; `0` disables throttling. |
| `defaults/scancooldowns/dmminutes` | `15` | Per-caller DM scan cooldown. |
| `defaults/scancooldowns/groupminutes` | `0` | Per-caller, per-group scan cooldown; zero allows immediate repeat scans. |
| `defaults/scancooldowns/contactminutes` | `0` | Per-sender cooldown for shared contacts in DMs. A positive value silently skips repeat cards during the cooldown. |

Hours must be whole numbers from 1 to 87600. The effective reminder must precede
removal for each source. The effective administrator reminder must also precede
automatic denial. Scan cooldowns are whole minutes from 0 to 5256000.
Per-source timing overrides live inside that source's `<gateway>`; omit them to
inherit. Admission hours, polling, universal defaults and scan cooldowns are
configured in XML rather than through additional chat commands.

Reminder/removal time starts when the bot successfully sends that source's
question, not when the request is discovered or when the applicant reads it.
Timers are per source request and survive restarts. Existing requests retain
their recorded durations after a configuration change. Pauses freeze remaining
time. A qualifying answer ends the unanswered-screening timer and starts a separate
administrator review timer when Assistant accepts the answer. Later messages do
not extend this window. The admin reminder quotes the answer and includes the
request's decision commands. Only the current reviewers for that source in
the room receive it. Turning off `mentionadmins` keeps delivery unchanged.

At the review deadline, Gateway rechecks the native request and current permissions
before denying it. Same-group screening removes the provisional member. If source
administrative actions are disabled, the review finishes locally with an explicit
manual-action notice and leaves the native request pending. Temporary permission
loss defers automatic denial, with retries every 15 minutes or on relevant group
updates. Network and Android scheduling can delay execution.

Existing reviews from app versions without review timers receive a full review
window on first recovery after updating. Omitted new XML fields use the built-in
12/72-hour defaults, and the new response messages have built-in fallbacks.
Update the XML help sections to advertise the new commands.

The fallback checks enabled sources plus locally known groups administered by
the bot, including groups using only the existing ACI-Blocklist request checks.
It respects pause/throttle and checks shared XML freshness. Android scheduling,
network latency and server backoff can delay a pass; 30 seconds is not a hard
join-detection guarantee.

`<responses>` contains `<message id="..."><text>...</text></message>` entries.
The template documents the supported placeholders, including native applicant
and administrator mentions, source/group names, confirmed outcomes, scan results
and cooldown values. `administrator_reminder` also accepts `{remaining_hours}` and
`{decision_commands}`; `review_timeout` uses `{confirmed_action}` to distinguish a
confirmed denial from a manual-action result. Keep placeholders when customizing wording. Available IDs:

- Greetings/status: `greeting`, `status`, `gateway_status`, `dm_status`, `groupid`.
- The [private Gateway status](docs/gateway/README.md#admin-help) uses the `gateway_status_*` messages for source settings, room summaries and labels. The `!gateway` command response arranges `{gateway_status}` and `{gateway_help}` for both `!gateway` and `!gateway help`.
- Errors: `error`, `permission_error`, `dm_delivery_failure`.
- Screening/audit: `waiting_for_review`, `response_too_short`, `spam_reminder`, `timeout`, `blocklist_rejection`, `approval`,
  `denial`, `manual_finish`, `administrator_notification`, `administrator_reminder`, `review_timeout`.
- Scans: `scan`, `scan_cooldown`, `scan_wait`, `scan_ready`, `scan_no_groups`.
- Contact checks use `contact_listed`, `contact_not_listed`, `contact_missing_aci`, `contact_multiple`, `contact_unavailable` and `contact_wait`.

`<help>` contains `<section scope="..."><text>...</text></section>` entries.
Scopes are `public`, `group-admin`, `group-scan`, `group-aci`, `group-cleanup`, `group-blocklist-cleanup`, `blocklist-admin`, `source-admin`, `gateway-admin`,
`review-admin`, `review-approve`, `review-deny`, `dm-group-admin`, `owner` and
`owner-group`. Keep public wording suitable for everyone; privileged commands
belong in their scoped sections. `owner` covers controls usable in DM or groups;
`owner-group` is added only to the owner's group help. Uploaded XML controls the
wording, so app updates alone do not expand an old abbreviated help section.

Keep exact command entries for `!gateway`, `!question`, `!approve`, `!deny`, `!groupid`, `!scan`, `!aci`, `!cleanup`, `!blocklist`
and the help aliases. Their `<active>1</active>` / `<active>0</active>` values
control those command families; arguments do not need separate XML triggers.
These command switches are separate from a source's Gateway `enabled` setting.
Disabling the `!gateway` command family does not pause background screening;
use `!gateway disable` in the source or the owner's Gateway throttle for that.
XML publications preserve unrelated content, escape question text and use
two-space structural indentation. Success is confirmed after an accepted write;
failed writes do not produce cached success replies.

### Owner controls

Only the configured exact `ADMIN_ACI` can use `!admin` controls. Group administrator
status does not grant owner access. The following work in DM or groups:

| Command | Effect |
| --- | --- |
| `!admin disable all` | Emergency pause of Assistant automation and configured commands, except ACI-Blocklist reporting. |
| `!admin enable all` | Resume automation and enable all configured commands; remains available for recovery. |
| `!admin disable <trigger>` / `!admin enable <trigger>` | Toggle the command matching that exact trigger and all its aliases. |
| `!admin gateway throttle <groupID> enable` / `!admin gateway throttle <groupID> disable` | Silently pause/resume all Gateway functionality for the specified group. Throttle leaves unrelated commands and ACI-Blocklist reporting available. |
| `!admin group category create <category>` | Create a public-list category. |

These owner commands require the relevant group context; send them in that group:

| Command | Effect |
| --- | --- |
| `!admin group status` | Inspect the current group's list/autoupdate state; silent entries are marked `[silent]`. |
| `!admin group enable autoupdate <description>` | Associate the matching listed description with this group's ID and update its saved invite link when available. |
| `!admin group disable autoupdate` | Disable listed-link autoupdate, retaining the saved ID/link. |
| `!admin group add <category> <name>` | Add the current group to an existing category using its enabled invite link, with autoupdate enabled. |
| `!admin group move <category>` | Move the current group's existing entry to the end of another category. |

For example, use `!admin group add "Live Music" My group` for a category containing
spaces. These list commands do not change Signal's invite-link or group permissions.
For detailed list-management behavior, see [the command reference](docs/commands/README.md#admin-commands).

### Shared rooms, same-group mode and final outcomes

In a shared lobby, one subsequent qualifying answer satisfies all questions
already outstanding for that applicant. A later source request issues its own
question and needs a new answer. Assistant sends separate review summaries
for source-only and delegated requests. A room admin who only reviews mode 2
requests receives no mode 1 summary. Only reviewers for sources with
`mentionadmins=1` are pinged, without repeated pings for unchanged requests.
Known memberships are limited to groups the bot can establish from available
ACI-matched state; they are not a directory of all the applicant's Signal groups.

When source and lobby IDs are equal, `admin=1` and actual bot administration are
required. Admitting the applicant for screening consumes the native join request
and grants ordinary full membership. Signal has no quarantine role. `!approve`
confirms that membership; denial, a blocklist rejection, unanswered expiration or
administrator review expiration removes the provisional member. Approval prevents subsequent lobby cleanup from
removing that permanent member.

Each decision resolves only its source request. Manual source approval/denial or
request cancellation is reconciled on the next relevant state update. Separate
lobby cleanup waits until no active reviews remain and removes only membership
the bot created; preexisting lobby members stay.

A confirmed human administrator removal from the lobby finishes the associated
Gateway reviews without approving/denying the remaining native source requests.
The old request generations are not automatically re-added or prompted again.
A voluntary leave, or an unknown/unattributed departure, fails screening and
triggers source denial when permitted; adminless sources require human action.
A proven new join-request generation can start a new review.

With lobby media deletion on, Assistant requests deletion of active applicants'
attachments, voice messages, files and messages containing links. A link in
the applicant's own text disqualifies the whole message as a screening answer
even without a preview. With deletion off, plain URLs count as ordinary text.
Native link previews, with or without a thumbnail, never count as answers.
Media, captions, reactions, edits, commands, empty messages and quoted-only
content also do not pass screening. Signal's long-text transport attachment
counts as text. Deletion depends on Signal's permissions and time limit.

With `isolateusers` enabled, Assistant sends each screening reply to the
applicant, lobby admins and admins of that request's source group who are
in the lobby. This applies to every page. After the applicant leaves, only
eligible admins receive the outcome. If nobody remains, Assistant skips the
notice. A retry can lose recipients but cannot add new ones. Admin lookups,
scans and reviewer notifications keep their own access rules.

The waiting-for-review reply quotes the applicant's answer. Unanswered
reminders repeat the question in their own text. Use `{spamtext}` to place it
in the `spam_reminder` template. Assistant appends it for older templates.

For messages **from applicants**, Assistant sends an admin delete for
each active applicant's message only to other non-admin members. The author,
Assistant (including linked devices), room admins and source admins retain their
copies. The queued recipient list cannot grow, and current admin roles and policy
are checked again before each attempt. When `deletemedia` is enabled, Assistant
requests deletion of media and messages containing links for everyone.

This is moderation after delivery, not a private conversation: other members may
see the original or notification before deletion, retain screenshots, or use a
client that ignores deletes. It does not prevent direct messages between members.
Use separate rooms or private messaging when confidentiality is required.

The new responses can be customized in XML. `response_too_short` supports
`{min_response_chars}`, `{response_chars}` and `{spamtext}`, as well as
`{applicant}` and `{source_name}`. Both new responses have built-in fallback
text for existing configurations. Short-answer reminders are limited to once
per source every 30 seconds; individual short messages are never combined to
reach the minimum.

Gateway keeps current workflow/timer state in its separate encrypted database,
and the room chat supplies the human audit trail. Completed tracking is pruned
when no longer needed. For implementation details and recovery behavior, see
[the Gateway reference](docs/gateway/README.md) and
[the agreed behavior](docs/gateway/DECISIONS.md).


## Contributing Code

If you want additional features feel free to contribute code changes.

## Contributing Ideas
Have something you want to say about Open Whisper Systems projects or want to be part of the conversation? Get involved in the [community forum](https://community.signalusers.org).



### What we need
Group rebuild protection.
Automatic spam removal.


## Documentation
Looking for documentation? Check out the wiki!

https://github.com/signalapp/Signal-Android/wiki

# Legal things
## Cryptography Notice

This distribution includes cryptographic software. The country in which you currently reside may have restrictions on the import, possession, use, and/or re-export to another country, of encryption software.
BEFORE using any encryption software, please check your country's laws, regulations and policies concerning the import, possession, or use, and re-export of encryption software, to see if this is permitted.
See <http://www.wassenaar.org/> for more information.

The U.S. Government Department of Commerce, Bureau of Industry and Security (BIS), has classified this software as Export Commodity Control Number (ECCN) 5D002.C.1, which includes information security software using or performing cryptographic functions with asymmetric algorithms.
The form and manner of this distribution makes it eligible for export under the License Exception ENC Technology Software Unrestricted (TSU) exception (see the BIS Export Administration Regulations, Section 740.13) for both object code and source code.

## License

Copyright 2013-2023 Signal

Licensed under the GNU AGPLv3: https://www.gnu.org/licenses/agpl-3.0.html

Google Play and the Google Play logo are trademarks of Google LLC.
