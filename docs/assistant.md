# Working on Signal Assistant

The [Assistant source](../app/src/main/java/org/thoughtcrime/securesms/assistant) and
[tests](../app/src/test/java/org/thoughtcrime/securesms/assistant) use the same package layout.
For user-facing behavior, see the [commands](commands/README.md) and [Gateway](gateway/README.md) guides.

| Package | Where to start |
| --- | --- |
| `integration` | `AssistantMessages` receives stored messages. `AssistantGroupUpdates` handles committed group changes. |
| `commands` | `CommandRoute` selects a worker. `GroupCommand` parses arguments and quoted targets. `CommandController`, `AdminCommands` and `CommandHelp` coordinate actions and replies. |
| `gateway` | `GatewayCommands` handles settings and administrator commands. `GatewayEngine` coordinates membership, `GatewayScreening` handles prompts and replies, and `GatewayReview` applies decisions. |
| `blocklist` | `BlocklistCache`, `BlocklistReports`, `BlocklistCommands`, `ContactBlocklistCheck` and `GroupScanCommand` handle list access, reports, additions and checks. |
| `moderation` | `CleanupCommands` handles both `!cleanup` and `!blocklist cleanup`. `AciLookupCommand` handles `!aci`. |
| `directory` | `CommandGroupLinkResolver` resolves directory entries against Signal groups and invite links. |
| `configuration` | `CommandDocument` owns the XML, including directory entries. `GatewayConfiguration` reads Gateway settings. `CommandReply` carries text, styles and mentions. |
| `github` | `GitHubAutoReply` coordinates cached replies. `GitHubCommandsRepository` and `GitHubBlocklistUpdater` perform remote reads and writes. |
| `jobs` | `AssistantJobs.factories()` registers persistent workers with Signal's `JobManagerFactories`. |

## Following a command

1. `DataMessageProcessor` calls `AssistantMessages.onInserted` after storing the message. It queues command handling and Gateway screening independently in the incoming batch. A shared contact in a DM has its own check, even when it has a caption.
2. `CommandRoute.match` classifies text at intake and when queued work runs. A match only selects a handler. The worker loads the saved message and the handler checks permissions against current state. For a quoted command, `GroupCommand.parse` verifies the original author and thread. A missing quote must never turn targeted cleanup into group-wide cleanup.
3. `GatewayCommandJob` handles Gateway controls, help, moderation and DM scans. `GitHubAutoReplyJob` handles XML replies, general owner commands and group scans. For a group scan, `CommandController` checks the cooldown before the reply worker renders the result and rechecks the sender's admin role.
4. A scan can show cached results while a refresh runs. Blocklist cleanup requires `BlocklistCache.refresh()` to succeed. A failed fetch and a successful fetch of an empty list have different meanings.

Group changes take a separate path. After a transaction commits, `GroupTable` calls
`AssistantGroupUpdates.onCommitted` to notify Gateway and queue reporting. Native
group operations stay in Signal's `groups/GatewayGroupActions.java` and
`groups/BlocklistGroupActions.kt` alongside the group lock.

## Following a Gateway request

Start at `GatewayEngine.step`. It reconciles pauses, membership and the native
request generation before dispatching the current phase. `GatewayRequest` holds
the persisted phase and calculates deadlines from the durations saved at intake.

1. `GatewayEngine` records join requests and handles admission. `GatewayScreening` waits for membership and a confirmed prompt send before starting the response timer.
2. `GatewayEngine.answer` reconciles pending sends before `GatewayScreening` checks the reply against each source's deadline and minimum length. `GatewayStore.satisfy` moves the matching requests to review in one transaction.
3. `GatewayReview` notifies administrators, schedules reminders and rechecks permissions before applying a decision. A manual decision can also arrive before screening completes.
4. `GatewayEngine` handles departures, outcome messages and cleanup. Another active review in the same room can still need that membership.

Use `GatewayStore.activeReviews(room, aci)` for one applicant's reviews in
request order. `GatewayStore.selectReview` resolves a displayed number and
requires a single match when the command omits it. Keep the version checks
when saving after a Signal operation. A concurrent decision may have changed
the request. Tests use a fake `GatewayPlatform` to exercise those races.

## Testing a change

Run the Assistant suites and the receive and group action tests from the repository root.

```sh
bash ./gradlew :Signal-Android:testPlayProdDebugUnitTest \
  --tests 'org.thoughtcrime.securesms.assistant.*' \
  --tests 'org.thoughtcrime.securesms.messages.DataMessageProcessorTest_gatewayReplies' \
  --tests 'org.thoughtcrime.securesms.groups.v2.processing.GroupsV2StateProcessorTest' \
  --tests 'org.thoughtcrime.securesms.groups.BlocklistGroupActionsTest'
```

Add workflow cases to the relevant feature suite. The shared Signal database
setup lives in `integration/AssistantIntegrationTest.kt`. Check command dispatch
in `CommandRouteTest` and existing job keys in `AssistantJobsTest`. When moving
code, preserve the keys and serialized fields so queued work survives an update.
