# Feature Specification: Todoist provider

**Feature Branch**: `013-todoist-provider`

**Created**: 2026-11-28

**Status**: Implemented (needs a real-account check once the Todoist app is registered)

**Input**: User description: "Create a todoist provider" (Microsoft To Do is going away, so Todoist
is offered as the place to move to.)

## At a glance

Todoist joins Google Tasks and Microsoft To Do as a service the app can sync with, one at a time
(constitution Principle III). It is a new `:provider:todoist` module behind the same
`TaskProvider` interface, bound in DI like the other two, so the sync engine, database and screens
are unchanged apart from the new choice in the service list.

```mermaid
flowchart LR
    UI["sync account page"] -->|"pick Todoist"| Session["AccountSession"] --> Connector["AccountConnector"]
    Connector --> Provider["TodoistProvider"]
    Provider -->|"Custom Tab"| Consent["Todoist consent page"]
    Consent -->|"duenorth-todoist://auth?code"| Redirect["TodoistRedirectActivity"] --> Provider
    Provider -->|"code + client secret"| Token["/oauth/access_token"]
    Provider <-->|"POST /api/v1/sync<br/>commands + changes"| API[("Todoist API v1")]
    Provider <--> Mirror[("copy of the account<br/>(no-backup files)")]
    Engine["SyncEngine"] --> Provider
```

## How it maps

| Due North | Todoist |
|---|---|
| list | project (archived ones are left out); the Inbox is the default list |
| task | top-level item (`content`) |
| details | `description` |
| due date | `due.date` (date only; a time Todoist holds is kept there, the app shows the date) |
| star | priority 4 ("P1"); clearing the star sets priority 1 |
| steps | every subtask under the task, at any depth, in Todoist's order |
| completed | `checked`; completing uses `item_close`, so a recurring task moves to its next date |
| task and step order | `child_order`, changed with `item_reorder` (manualOrder = true) |
| list order | stays on the phone, as for the other services |

Sections are not shown: their tasks follow the tasks outside any section. Labels, comments,
reminders and durations are not touched (Principle VI).

## Requirements

- **FR-900**: The service list offers Todoist between Google Tasks and Microsoft To Do, with "sign in
  with your Todoist account" before connecting. It is disabled with "not set up in this build yet"
  when the build has no `todoist.clientId` and `todoist.clientSecret`.
- **FR-901**: Sign-in opens Todoist's OAuth page (`https://app.todoist.com/oauth/authorize`, scopes
  `data:read_write,data:delete`, a random `state`) in a Custom Tab. The redirect to
  `todoist.redirectUri` (default `duenorth-todoist://auth`) is caught by `TodoistRedirectActivity`,
  the `state` is checked and the code is traded for tokens at
  `https://api.todoist.com/oauth/access_token` with the client secret. Closing the page without
  signing in ends the attempt with "Couldn't sign in to Todoist" and the reason.
- **FR-902**: Tokens are kept in private preferences, encrypted with an AES key held in the Android
  Keystore. Access tokens are refreshed with the refresh token when they are within a minute of
  running out, and once more after a 401; each rotated refresh token is written before it is used.
  A refused refresh forgets the tokens and marks the account as needing sign-in.
- **FR-903**: All reads and writes go through `POST /api/v1/sync`. Each answer is merged into the
  provider's copy of the account; each list's change cursor is a version of that copy
  (`td:<epoch>:<version>`), so one Todoist sync serves every list in a pass (a copy refreshed in
  the last three seconds is reused). A cursor from before a sign-in, or older than the changes the
  copy still remembers, is refused with `CursorExpired` and the list is fetched in full.
- **FR-904**: A task moved to another project, deleted, or made a subtask is reported as deleted
  from its old list; a subtask that is added, edited, completed, moved or deleted reports its task
  as changed.
- **FR-905**: Completed tasks and steps seen after sign-in stay in the copy, because a full Todoist
  sync lists only open items. Tasks completed before connecting don't come over, as Todoist keeps
  them in its archive.
- **FR-906**: "Clear completed" deletes up to 100 tasks per request; tasks already gone count as
  deleted, and tasks Todoist refuses are reported as refused.
- **FR-907**: Switching to or from Todoist follows the existing flow: sign out of the old service
  (which also forgets Todoist's tokens and copy), then sign in to the new one; leaving "this phone
  only" can copy its lists and tasks up to Todoist.
- **FR-908**: The client ID, client secret and redirect URI come from `local.properties` or the CI
  secrets `TODOIST_CLIENTID`, `TODOIST_CLIENTSECRET` and `TODOIST_REDIRECTURI`, never git.

## Tests

- The shared `TaskProviderContractTest` runs against `FakeTodoistServer`, a MockWebServer stand-in
  for the sync and token endpoints that answers the way Todoist documents (one account-wide sync
  token, full syncs without completed items, `sync_status` and `temp_id_mapping`).
- `TodoistProviderTest` covers web edits, moves between projects, subtask changes, ordering, the
  star, one request per sync pass, expired cursors, the copy outliving the provider, 401 retry,
  rate limits and bulk deletes. `TodoistTokensTest` covers the code exchange and refresh rotation.
- Screenshots (light and dark): `account_todoist_signing_in`, `account_todoist_error`,
  `sync_account_todoist`, `switch_to_todoist`.

## Open points

- Built from Todoist's API v1 documentation and checked only against the fake server. Validation
  scenario V10 in quickstart.md needs a real account once the app is registered.
- Todoist only signs in registered apps with their client secret (PKCE is offered only to apps
  that register by metadata document), so the secret ships inside the APK, as it would for any
  Todoist mobile client. If Todoist turns down a custom-scheme redirect, an https App Link would
  be needed instead.
