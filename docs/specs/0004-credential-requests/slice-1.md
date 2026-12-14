# Slice 1: GitLab credential requests - request, approve, mint, rotate, expire

Status: implementing (2026-11-24; the user decided P1-P8 and chose not to wait for M2's second
run). Implemented; `./gradlew check` green (unit S1-S5, S20-S23, contract S6-S16, S18-S20, S22).
e2e S17 passed on the host 2026-12-14 (second run; the first failed on a wrong test assumption,
fixed - see `docs/status.md`). `done` once `binaryTestNative` and M2's second run have passed on the
host too · Epic: [`epic.md`](epic.md) (decisions 1-8, facts 2, 3, 5, 9, 10) · Ships as: 0.7.0

## Problem

An agent in a sandbox that needs to call the GitLab API or use git over HTTPS on gitlab.com has no
credential, and the only ways out today are "stop" or "paste a broad personal token". The spike
(epic slice 0) showed every piece needed to do better works: the user's `glab` login can mint a
fine-grained PAT for one project, sbx substitutes it behind a placeholder (also inside git's Basic
auth), and a token can be swapped under the same placeholder while the sandbox runs.

## Scope

The whole request → approval → token path for **one GitLab instance** (by default the one `glab`
is logged in to), with the **REST API** as the agent-visible use. git over HTTPS works already
(Basic with the placeholder as password, fact 3) but is made convenient in slice 2; the
credentials view, manual revoke and restart reconciliation are slice 3.

### Measured for this slice (M1-M5)

The daemon reads the user's token and calls GitLab over HTTP itself (decision P1), so what matters
is how `glab` hands out that token and keeps it valid. Measured 2026-11-24 on the host with
`scripts/diagnose-glab-token.sh` (glab 1.131.0, gitlab.com, the spike's scratch project and a
scratch group `goversbx-spike-group` with one project).

| # | Question | Result |
|---|---|---|
| M1 | Which instance does `glab` use by default? | `glab config get host` → `gitlab.com`; `glab auth status` lists the hosts it knows (here only that one). |
| M2 | The OAuth token from `glab config get token --host H`: lifetime, and does a `glab` call refresh it and write it back? | `is_oauth2: true`, and **`glab config get oauth2_expiry_date --host H` prints its expiry** (`2026-11-24T17:46:41+01:00`, about 2 h after login). `glab api user` before the expiry leaves token and date unchanged. **Refresh after the expiry: not yet measured** - a second run after 17:46 local is needed. |
| M3 | Token in the OS keyring: what prints it? | Not measured with a keyring login. With the token in the config file, `glab auth status --hostname H --show-token` prints the same token as `config get token` - the candidate fallback. |
| M4 | A **group**-scoped token with `read_project`/`download_code`/`push_code` (catalog boundary of the code permissions: `PROJECT` only) | **Created (201) and works** for a project in the group: `GET /projects/:id` 200, `git ls-remote` with Basic ok. So permissions with a `PROJECT` boundary may be granted on a group, and then cover the group's projects. |
| M5 | The slice's calls over HTTP with the user's token | `GET /projects/<path>` 200; missing project/group → 404 `{"message":"404 Project Not Found"}` / `"404 Group Not Found"`; `POST /api/graphql accessTokenPermissions` 200 with **695** permissions with the user's token, while an anonymous query a few minutes later still answers 686 - **the catalog depends on who asks**, so the daemon fetches it with the user's token; `POST /user/personal_access_tokens` with an `expires_at` in the past → **201 with `"active": false`** (no error); `DELETE /personal_access_tokens/:id` 204, and **204 again** for the same id. |

Consequences for the contract below: the daemon reads `oauth2_expiry_date` and refreshes through
glab **before** a call when the token is past or within five minutes of it (pending M2's second
run), not only after a 401; a group resource accepts permissions whose boundaries contain
`PROJECT` or `GROUP`; a mint answer with `active: false` is a failed mint (the token is revoked);
revoking is idempotent, so retrying a failed revoke is safe; the catalog is never pinned by count
or content in tests beyond the recorded answer.

## Contract

### MCP tools (`goversbx-network` server, same endpoint, same identity check)

Every tool - `list_credential_permissions` too, since each call runs the token source and calls
GitLab with the user's token - resolves the sandbox exactly like `request_network_access` does
(identity header → `SandboxIdentityApi.resolveSandbox`, unresolved → register + "please retry",
no request created). The resolved sandbox is an **incarnation** - its name and the `sbx ls` id the
identity token was registered for (unknown for a token registered before ids were recorded, or by
name for a sandbox `sbx ls` does not list) - and every credential call carries both.

```
list_credential_permissions(provider?, category?, resource?, query?)
  ()                              -> the providers: "gitlab (gitlab.com)"
  (gitlab)                        -> its categories with one line each (from the catalog)
  (gitlab, category)              -> that category's resources with their description
  (gitlab, category, resource)    -> its permissions: name, description, project/group
  (gitlab, query)                 -> permissions whose name, resource or description match (max 20)
  Unknown provider/category/resource: an error naming the valid values one level up.

request_credential(provider, resource, permissions[], reason, expiresInHours?, timeoutSeconds?)
  provider       "gitlab"
  resource       a project path (acme/shop) or a group path (acme)
  permissions    catalog names, e.g. ["read_project", "push_code"]
  expiresInHours 1..168, default 8
  timeoutSeconds 1..120, default 25 (as request_network_access; omp's MCP client gives up after 30 s)
  -> Approved / Denied / Still pending + requestId (texts below)

check_credential_status(requestId)        -> the same three answers, without waiting
list_credentials()                        -> what this sandbox holds now: provider, resources with
                                             permissions, expiry, the placeholder - never a value
```

Refused before a human sees anything (tool error, no request): unknown provider; a permission not
in the catalog (fact 5: GitLab answers those with a 500); a permission whose catalog boundaries
contain neither `PROJECT` nor `GROUP` (on a group, `PROJECT` permissions cover its projects, M4);
a resource path that is not plain (see `describe` below: no lookup at all); a resource the user
cannot see (`describe` fails: 404 → "no such project or group visible to the user"); a `reason`
longer than 1000 characters; `expiresInHours` out of range is clamped like `timeoutSeconds`.
**Already held**: if the sandbox's current credential (active, not past its expiry, on the current
instance) covers every requested permission on that resource, the answer is the Approved text at
once, without a request. Anything a tool did not expect is answered with a generic error - never
an exception's message.

Answers (the placeholder literal per P2):

```
Approved - this sandbox's GitLab credential now covers acme/shop: read_project, push_code
(acme/docs: download_code) until 2026-11-24T23:10Z. Use the placeholder
goversbx-gitlab-token-placeholder-v1 as the token: API calls with
"PRIVATE-TOKEN: <placeholder>" or "Authorization: Bearer <placeholder>" to https://gitlab.com/api/v4;
git over HTTPS with username oauth2 and the placeholder as password. requestId=…

Denied - the GitLab credential was not extended (acme/shop: push_code). Nothing changed for
this sandbox. requestId=…

Still pending - no human decision yet. Check back later with check_credential_status(requestId="…").
```

The human may approve **fewer** permissions or a shorter expiry: the Approved text then lists what
was granted, and names what was left out.

### Admin API (loopback listener, token-gated - all under `/api/*`)

```
GET  /api/credential-requests?status=PENDING|APPROVED|DENIED
     each: id, sandbox, provider, resource {path, kind, id, webUrl}, requested permissions with
     catalog descriptions, current scope of the sandbox's credential, reason, requested expiry,
     createdAt, status, decision
POST /api/credential-requests/{id}/approve  {permissions: [...subset], expiresAt: ISO-8601, decidedBy?}
POST /api/credential-requests/{id}/deny     {decidedBy?}
GET  /api/credentials                       each sandbox's credential: scope, expiry, token id, generation
```

`approve` without `permissions` takes all requested; with permissions outside the request → 400.
`expiresAt` must lie between now + 1 minute and now + 7 days → else 400. Absent (e.g. Approve on a
notification) → the default, which **never extends rights the sandbox already holds**: with a
current credential, its expiry (capped at now + 7 days); when that is less than a minute away
there is no such default → **409** `{error, code: "decide-in-dashboard"}`, nothing minted, the
request stays pending (the notification says to decide in the dashboard). A first grant gets the
requested hours from the request's creation (from now, if that is already over). (This replaces
the epic's "the later of the current expiry and the requested one", which let one click on a
notification extend held rights for up to 7 days.) An approval that fails to mint or attach answers
502 with the reason and leaves the request **pending** (the human may retry or deny); the sandbox
keeps its previous token.

### Dashboard

A second section "Credential requests" next to network requests, same SSE stream and
notifications, same auto-open rule (a pending credential request opens the dashboard when none is
connected). A row shows: sandbox, provider, resource (kind, path, link to its web URL - from
`describe`, never the agent's raw string unescaped), reason, **the resulting token** (current
scope, requested additions marked new, each addition a checkbox with GitLab's description), one
expiry field (default as above - never extending what the sandbox holds; a later expiry is the
human's explicit choice and marked as extending rights the sandbox already holds),
Approve / Deny. Decided rows show the outcome and the token's id and expiry. A small table lists
the active credentials (read-only in this slice).

### The `credentialaccess` context

Same shape as `networkaccess`: `domain` → `application` (+ `port`) → `adapter`, published `api`.

- **domain**: `CredentialRequest` (pending until decided; `approve(grantedPermissions, expiresAt)`
  / `deny()` guard themselves like `NetworkAccessRequest`; carries the asking incarnation's
  `sandboxId`); `SandboxCredential` (one per sandbox and provider instance): `sandboxId` (the
  incarnation it was minted for, null when unknown), `scope` (resource → permissions), `expiresAt`,
  `tokenId`, `generation`, `state`; `PendingRevoke` (provider, instance host, token id);
  `Scope.plus(addition)` / `minus`, pure. `PermissionCatalog` (name → category, resource,
  description, boundaries) as a value object the provider fills.
- **application** `CredentialAccessService`: create/await/check requests, list, approve/deny,
  expiry. **Approval = rotation** (epic decision 8), serialized per sandbox:
  1. scope = current scope (read **now**, not at request time) + granted addition;
  2. `CredentialProvider.mint(scope, expiresAt)` → token id + value; failure → 502, nothing else;
  3. **save** the new token id as a pending revoke - every token id is in `credentials.json` before
     it can be anywhere else. A failed save → `revoke(new id)`, 502, nothing attached. An answer
     with `"active": false` (GitLab creates already-expired tokens without an error, M5) is a
     failure: that token is revoked;
  4. `SandboxSecretPort.attach(sandbox, host, placeholder, value)` (`set-custom --value-stdin`,
     same placeholder every generation); failure → `revoke(new id)`, 502;
  5. **save** the credential (new token id, generation + 1, scope, expiry, the incarnation's id);
     the new id is no longer pending, the previous token id is;
  6. `revoke(previous token id)`, then **save** without it; a failed revoke stays pending - saved,
     retried at every expiry tick and after a restart (the old token is already out of the sandbox);
  7. network: `NetworkAccessApi.allowHost(sandbox, gitlabHost, "credential request <id>")` (new,
     see below) if the instance host is not yet allowed for that sandbox.

  **Crash windows** (the daemon stops between two steps): after 2 and before 3, the token id is
  known nowhere - it stays valid until GitLab's date expiry, never in a sandbox (as a mint answer
  lost after a timeout). From 3 on, the saved state lists the new id as pending: a restart revokes
  it - also after 4, before 5, when it is already in the sandbox, which then holds a revoked token
  (the fail-safe direction) while the file still shows the previous credential. After 5, the
  previous id is pending and revoked at restart. A save that fails at 5 or 6 keeps the state in
  memory and saves it again at the next tick; a restart before that ends as the crash would.
  Pending revokes are revoked only on the instance they were minted on (skipped with a warning
  otherwise, see below); the tick leaves the pending id of an approval still running alone.
- **Expiry**: one scheduled tick per minute (the first right at start). A credential past
  `expiresAt` → `detach` (`sbx secret rm --sandbox --placeholder --force`), `revoke`, state
  `expired`, event to the dashboard; a failed revoke is saved as pending. Each tick also saves again
  after a failed save and revokes every pending token - after a restart, whatever the previous run
  left. GitLab's own `expires_at` (the day after, fact 8) is the backstop when the daemon was down.
  A sandbox whose lock is busy (an approval running) is skipped and retried at the next tick, and
  the tick catches everything, so one stuck sandbox or error cannot stop expiry for all.
- **Current credential, incarnation and instance**: what a sandbox holds is its credential when
  `active` and `expiresAt` is still ahead (the tick may lag a minute) - only that one is "already
  held" or merged into a new token. A credential belongs to a sandbox **incarnation**: when a
  request or approval comes from an incarnation whose id differs from the stored credential's
  (both known), that credential is from a removed sandbox with the same name (common with
  `goversbx run`; removing a sandbox drops its secrets): it is retired - its token revoked (a
  failure stays pending), state `revoked`, event to the dashboard - and never merged, never
  answered as held, never shown as held in the dashboard; `list_credentials` of either incarnation
  does not show the other's. An unknown id on either side changes nothing. Each credential also
  remembers the `instanceHost` it was minted on. When the provider points at another instance now
  (a new setup, glab's host changed), the stored credential is not answered as held and not merged,
  and its revoke (at rotation, expiry or retry) is skipped with a warning - its token id means
  nothing on the other instance; the token stays valid until GitLab's date expiry, and the secret is
  still detached at expiry.
- **ports**: `CredentialProvider` (`instanceHost()`, `apiUrl()`, `status()`, `catalog()`,
  `describe(path)`, `mint(scope, expiresAt)`, `revoke(tokenId)`), `SandboxSecretPort` (`attach`,
  `detach`), `CredentialStore` (persistence: credentials and pending revokes; `save` throws when
  the file cannot be written).
- **adapters**:
  - `adapter.gitlab.HttpGitLabProvider` (decision P1): calls the GitLab REST and GraphQL API over
    HTTP (`java.net.http`, `Authorization: Bearer`), with the user's token from the **token
    source** below, resolved per call and dropped. The minted token's value is read from the
    response and handed on in memory only; a 201 with a token id but no value is revoked at once
    and fails the mint. The catalog (GraphQL `accessTokenPermissions`) is fetched at first use and
    cached for a day; entries without a category or resource are skipped. `describe` only looks up
    plain paths - segments of `[A-Za-z0-9._-]` separated by single `/`, none `.` or `..` - and
    needs a JSON object with an `id` > 0 as the answer. A request the JDK refuses to build (an
    invalid header value) is a provider error that never quotes the value.
  - `adapter.gitlab.CommandTokenSource`: the token is the stdout of a command, run without a shell
    around user input (argv list), never logged. It must be **exactly one line of visible,
    non-space ASCII**; anything else is "no token", with a message that never contains the output.
    **Default, no configuration**: `glab` found on `PATH` and logged in → host =
    `glab config get host -g` (M1; the global config only - a repo-local config could name another
    host), command = `glab config get token --host <host>`, falling back to the token line of
    `glab auth status --hostname <host> --show-token` when that prints nothing (keyring, M3).
    **Before a call**, if `glab config get oauth2_expiry_date --host <host>` is past or less than
    five minutes away: one `glab api user --hostname <host>` (glab refreshes its OAuth token, M2),
    then the token is read again. **On a 401** anyway: the same refresh (glab default) or the
    command again (any other command), and one retry. A second 401 → "the GitLab token from
    <source> is not accepted".
  - **Where commands run**: glab, the token command and sbx run in the daemon's state dir
    (`ProcessBuilder.directory`), and the launcher starts the daemon from there - never from the
    project directory, which a sandbox can write to.
  - `adapter.gitlab.FileGitLabSettings`: `~/.config/goversbx/gitlab.properties` (`url`,
    `tokenCommand`), written only by the dashboard's setup form, owner-only; when present it wins
    over the glab default.
  - `adapter.sbx.SbxCliSandboxSecretAdapter`: `secret set-custom --sandbox N --host <instance
    host> --env GITLAB_TOKEN --placeholder <literal> --value-stdin --no-input` and `secret rm`.
    **Never logs the value**, also not in dry-run (unlike the identity adapter, whose dry-run line
    contains the token on purpose). sbx is killed after 30 s (`destroyForcibly`), like the token
    command: a hung call must not hold the sandbox's lock forever.
  - `adapter.persistence.FileCredentialStore`: `credentials.json` in the state dir (owner-only,
    temp + rename, Jackson tree model like the registration store): per credential sandbox,
    sandboxId, provider instance, scope, expiresAt, tokenId, generation, state; `pendingRevokes`
    (provider, instance host, token id). Token values never. A file without `sandboxId` or
    `pendingRevokes` (written before they existed) loads: unknown ids, nothing pending. Loaded at
    start, so expiry and pending revokes still happen after a restart; a malformed entry is skipped
    on its own (logged), the others load. A failed write throws and leaves the previous file
    intact. Pending **requests** stay in memory (like network requests).
  - `adapter.web.CredentialAdminController` for the routes above.
- **Dry-run** (`GOVERSBX_SBX_DRY_RUN=true`, the default): the token could not reach a sandbox and
  minting a real one would only leave it lying around, so `request_credential` answers "credential
  requests need the daemon in real mode (GOVERSBX_SBX_DRY_RUN=false)" and creates nothing.
  `list_credential_permissions` works.
- **No usable token source** (glab missing, not logged in, or both `config get token` and
  `--show-token` print nothing, M3): the tools answer that GitLab credentials need a one-time setup in
  the dashboard (epic decision 6), and the dashboard shows the setup form once: GitLab URL
  (default `https://gitlab.com`; **https only** - only the test override `GOVERSBX_GITLAB_URL` may be
  plain http, so the user's token never travels in cleartext; a hand-edited http URL is refused
  too) and the command that prints the token (examples: `glab config get token --host gitlab.com`,
  `op read op://…`). "Check" runs it and calls `GET /user`; only a working source is saved.

### Cross-context changes

- `networkaccess.api.NetworkAccessApi.allowHost(sandbox, host, reason)`: applies the policy like an
  approval and records it as an already-approved request (so it shows in the dashboard's decided
  list with that reason). The credential context never imports `networkaccess` beyond its `api`.
- `AdminEventStream` moves from `networkaccess.adapter.web` to `admin` (daemon-wide, like the
  auto-opener that already reads it), with named events per context
  (`credential-created`, `credential-decided`, `credential-expired`).
- `McpContext.build` gets the credential api and registers the four tools.
- `sandboxidentity.api.SandboxIdentityApi.resolveSandbox(header)` → `SandboxRef(name, id)` replaces
  `resolveSandboxName`: the identity service keeps token → incarnation, saved in
  `sandbox-registrations.json` as an additive `tokenIds` map (an older file loads, its tokens with
  unknown ids). The reactive registration knows the id from `sbx ls`; a registration by name (the
  admin endpoint, `goversbx run` right after `sbx env create`) looks it up there, stopped sandboxes
  included.

### Not in this slice

- git convenience (credential helper in the sandbox), skill text for git - slice 2.
- Revoke / remove a right from the dashboard, sandbox-gone cleanup, orphan reconciliation after a
  crash between mint and attach, audit log file - slice 3. (Slice 1 logs mint/rotate/revoke with
  sandbox, scope and approver to the daemon log.)
- Fixed before the 0.7.0 release (user, 2026-11-24; from the slice-1 security review, findings 2
  and 8), now part of the contract above: a recreated sandbox no longer inherits the old one's
  rights (credentials belong to an incarnation), and failed revokes, as every token id, are saved
  and survive a restart (pending revokes in the store, `save` fails loudly). Left: a token whose
  mint answer was lost (timeout, crash right after the mint) is known nowhere and stays valid until
  GitLab's date expiry, never in a sandbox - orphan reconciliation, slice 3.
- Other GitLab instances than the one configured, other providers.
- The kit exporting `GITLAB_TOKEN` (P2).

## Scenarios

| # | Scenario | Level |
|---|---|---|
| S1 | `Scope.plus`: adding permissions to a held resource unions them, a new resource adds an entry, adding what is held changes nothing; `minus` removes and drops empty resources | `unit` |
| S2 | A pending `CredentialRequest` can be approved with a subset of its permissions and an expiry, or denied; approving a superset, or deciding twice, throws | `unit` |
| S3 | Approval with a fake provider and fake secret port: calls are mint(union) → attach(same placeholder) → persist → revoke(previous); the union is taken from the credential **at approval time** (a second request approved in between is not lost) | `unit` |
| S4 | Mint fails → nothing attached, nothing revoked, request still pending; attach fails → the new token is revoked, the previous stays, request still pending | `unit` |
| S5 | Expiry tick: a credential past `expiresAt` is detached and revoked once; one in the future is untouched; after a restart (store reloaded) the same happens | `unit` |
| S6 | `list_credential_permissions` walks providers → categories → resources → permissions of a recorded catalog, `query` matches by name/description, unknown values name the valid ones | `contract` (fake GitLab) |
| S7 | `request_credential` with an unknown permission, an unknown provider, or a resource `describe` cannot find: tool error, no request, no mint call | `contract` |
| S8 | Request → admin approve (subset, expiry) → recorded: `POST /user/personal_access_tokens` with `granular_scopes` = exactly the union and `expires_at` = the day after, then `sbx secret set-custom … --placeholder goversbx-gitlab-token-placeholder-v1 --value-stdin --no-input` whose stdin is the minted value; neither the minted value nor the user's token appears in any argv, daemon log line, admin API answer or file in the state dir | `contract` (fake GitLab + fake glab + `FakeSbx`) |
| S9 | A second request on the same sandbox → approve → mint(old ∪ new), set-custom (same placeholder), then `DELETE /personal_access_tokens/<old id>`; `list_credentials` shows generation 2 | `contract` |
| S10 | Already held permissions are answered Approved at once, without a request or a GitLab call | `contract` |
| S11 | Unregistered identity: the "please retry" answer, no request (as for network requests) | `contract` |
| S12 | Dry-run daemon: `request_credential` answers the real-mode message, nothing recorded | `contract` |
| S13 | No token source (glab missing, or `config get token` empty): the tools name the dashboard setup; `/api/credential-requests` still answers; after the setup form saved a working command, the next request goes through | `contract` |
| S14 | Approval also runs `sbx policy allow network gitlab.com --sandbox N` once, and the dashboard's network list shows it as approved with the credential request as reason | `contract` |
| S15 | Restart: a daemon started with the same state dir lists the credential and expires it on time | `contract` |
| S16 | Admin API: approve with permissions outside the request, or `expiresAt` beyond 7 days → 400; a credential request id on the network routes → 404 | `contract` |
| S17 | Real gitlab.com, real glab, real sbx: request `read_project` on the scratch project → approve via admin API → from inside the sandbox `curl -H "PRIVATE-TOKEN: <placeholder>" …/projects/<id>` is 200; request `download_code` → approve → `git ls-remote` with Basic `oauth2:<placeholder>` works; the first token answers 401; approve with `expiresAt` = now + 2 min → after expiry the sandbox gets 401 and the token is revoked on GitLab | `e2e` (opt-in `GOVERSBX_E2E_GITLAB_PROJECT`) |
| S18 | Token refresh: `oauth2_expiry_date` past or within five minutes → `glab api user --hostname H` runs before the call and the token is read again; a 401 anyway → the same refresh and one retry; a second 401 ends with the "not accepted" answer, no loop; a token with the expiry far away causes no glab call | `contract` |
| S19 | A mint answered with `"active": false` counts as failed: the token is revoked, nothing attached, request still pending | `contract` |
| S20 | A sandbox removed and created again under its name (new `sbx ls` id): its request is not "already held", the dashboard shows no current scope, the old token is revoked (state `revoked`) and nothing of it is merged into the new token; an unknown id on either side keeps the credential | `unit` + `contract` |
| S21 | Approval saves the new token id as pending before attach, then the credential with the previous id pending, then without it; a failed first save revokes the new token, attaches nothing, request still pending; a save that fails after the attach leaves the new id pending, revoked at restart | `unit` |
| S22 | A failed revoke of the previous token is in `credentials.json`; a daemon restarted with that state dir revokes it at its first tick and drops it from the file | `unit` + `contract` |
| S23 | `credentials.json` and `sandbox-registrations.json` written before `sandboxId`/`pendingRevokes`/`tokenIds` existed still load (unknown ids, nothing pending) | `unit` |

`contract`: `src/binaryTest` gains a fake GitLab (an HTTP server in the test JVM answering the
endpoints above from recorded bodies, recording requests) and a fake `glab` like `FakeSbx`
(records argv, answers `config get host|token` and `api user`); the daemon gets `GOVERSBX_GLAB`
(binary, default `glab` on `PATH`) and `GOVERSBX_GITLAB_URL` (test override of the instance URL).
These tests are also the native-image metadata for the new routes, JSON types, the HTTP client and
the GraphQL answer parsing.

### Admin API addition for the setup form

```
GET  /api/providers/gitlab          {url, source: "glab"|"command"|"none", usable: bool, user?}
POST /api/providers/gitlab          {url, tokenCommand} -> runs it, GET /user; saved only if 200
```

## Decisions (user, 2026-11-24)

1. **P1 - the daemon reads the user's token and calls GitLab over HTTP** (not through
   `glab api`). Token from `glab config get token` by default, refresh via glab on a 401 (M2),
   and - epic decision 6 unchanged - the dashboard asks once for URL and token command when no
   glab token is usable.
2. **P2 - placeholder literal `goversbx-gitlab-token-placeholder-v1`**, env name `GITLAB_TOKEN`
   on the secret, **not exported by the kit**: the tool answers carry the literal.
3. **P3 - credentials persisted in slice 1**, so expiry and revoke survive a restart; orphan
   reconciliation stays in slice 3.
4. **P4 - one instance** (glab's default host or the configured URL); the provider is `gitlab`.
5. **P5 - resource = a path**, `describe` decides project or group; on a group, permissions with
   a `PROJECT` boundary cover the group's projects (M4).
6. **P6 - approval also grants the network host** through a new `NetworkAccessApi.allowHost`,
   visible in the network list.
7. **P7 - credential requests refuse to run in dry-run mode** (the default).
8. **P8 - ships as 0.7.0**, with slice 2 if that is ready, else alone.
