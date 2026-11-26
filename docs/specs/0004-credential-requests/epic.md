# Epic 0004: credential requests - the agent asks, the human approves, goversbx mints a scoped token

Status: accepted (2026-11-24, the user answered the open questions the same day, see "Decisions");
slice 0 (spike) done 2026-11-24 - every fact it was for is measured, none ended the plan; slice 1
specified as a draft ([`slice-1.md`](slice-1.md), proposals P1-P8 and measurements M1-M6 open)

## Problem

goversbx lifts *network* walls. The next wall an agent hits is *authorization*: it can reach
`gitlab.example.com` but has no token, so it either stops or the human pastes a broad personal
token into the sandbox (or into a global `sbx secret`). Both are bad: the first costs a round trip
for every task, the second hands the agent far more than the task needs, for far longer, and
unaudited.

## Goal

An agent calls `request_credential` ("GitLab, project `acme/shop`, read+write repository, 1 day,
because I need to push branch `fix-123`"). The human sees exactly that in the dashboard, may narrow
it (fewer permissions, shorter expiry) and approves. The daemon - on the host, holding the user's
own GitLab admin credential, never visible to the sandbox - mints a **narrowly scoped,
expiring** token for exactly that resource, attaches it to **that one sandbox** as an sbx secret
(the agent only ever sees a placeholder; the proxy injects the real value), and revokes it when
it expires, when the human revokes it in the dashboard, or when the sandbox disappears.

## Non-goals

- A general secret vault. goversbx mints and revokes; storage stays in sbx's host credential store.
- Providers other than GitLab in this epic (the port is generic): Atlassian Jira and Confluence
  are epic 0007, GitHub (App installation tokens) is epic 0008 (user, 2026-11-24/25).
- Letting a project file grant credentials without a human (same rule as host sets: files in the
  workspace are agent-writable).

## Building blocks (verified vs. to verify)

| # | Fact | Status |
|---|---|---|
| 1 | `sbx secret set-custom --sandbox <n> --host <h> --env <VAR> --value-stdin` stores a sandbox-scoped secret; the sandbox's `<VAR>` holds a placeholder; the proxy replaces the placeholder **in request headers only**, never bodies. | docs (0.51) |
| 2 | Adding/updating a custom secret takes effect in a running sandbox without restart; **`--env` does not**. | **measured** (spike, sbx 0.54.0): set-custom on a running sandbox is substituted at once, a second set-custom under the same placeholder replaces the value live (rotation); `GITLAB_TOKEN` stays unset in every later `sbx exec` |
| 3 | Git over HTTPS authenticates with **Basic** (`base64(user:token)`). The sbx proxy substitutes custom-secret placeholders **inside Basic payloads** since sbx 0.32.0 (release notes: "Substitute custom-secret sentinels inside HTTP Basic auth payloads"). GitLab accepts a fine-grained PAT for git **only as the Basic password**: `Authorization: Bearer` and `PRIVATE-TOKEN` are refused for git (they work for the REST API). | **measured** (spike): Basic with the placeholder as password clones and pushes from the sandbox; Bearer and PRIVATE-TOKEN fail for git on the host and in the sandbox |
| 4 | GitLab **project/group access tokens**: `POST /projects/:id/access_tokens` (`name`, `scopes`, `access_level`, `expires_at`), revocable, bot user per token. Free on self-managed, **Premium+ on gitlab.com** ([docs](https://docs.gitlab.com/user/project/settings/project_access_tokens)). | GitLab REST docs (stable); **out: the target is gitlab.com Free** |
| 5 | GitLab **fine-grained personal access tokens**: GA in 19.2, Free tier, gitlab.com included ([docs](https://docs.gitlab.com/auth/tokens/fine_grained_access_tokens/)). Created for yourself with `POST /user/personal_access_tokens` and `granular_scopes: [{access: "selected_memberships", permissions: [...], project_ids/group_ids: [...]}]` ([docs](https://docs.gitlab.com/api/user_tokens/)). A group boundary covers the group's projects. Every request passes two checks: the token's permission and the owner's own access. Revoked with `DELETE /personal_access_tokens/:id` (own tokens). An unknown permission id is answered with **HTTP 500**, no validation message. | **measured** on gitlab.com Free (spike): created with glab's OAuth token (201, ids `read_project`/`download_code`/`push_code` accepted, response has one scope entry per project with `project_id`), REST and git work with it, revoke 204, the revoked token gets 401 |
| 6 | The daemon already holds per-sandbox identity (proxy-verified `X-Goversbx-Sandbox-Name`), runs `sbx` on the host, has an approval UI with SSE + notifications, and knows when a sandbox is gone (`sbx ls`). | implemented |
| 7 | Fine-grained permissions for git over HTTPS (token as the **password**): clone/pull = Code/Download, push = Code/Push, project boundary; LFS the same ([docs](https://docs.gitlab.com/auth/tokens/fine_grained_access_tokens_other/)). Container image push is not possible with a fine-grained token. | GitLab docs, read 2026-11-24 |
| 8 | `expires_at` is a **date**; the token expires at midnight UTC of that day. Shorter lifetimes must be enforced by revoking. | GitLab docs |
| 9 | `glab` on the host knows the GitLab host and holds a token. glab 1.131: **`glab config get token --host <host>`** prints it; `glab auth token` does not exist. After `glab auth login` it is an **OAuth token** (`is_oauth2: true`, not a PAT), and it may create fine-grained PATs. OAuth tokens expire; glab refreshes them when it makes a call itself. | **measured** (spike); the refresh path was not exercised (the token was valid) |
| 10 | GitLab publishes the **permission catalog**: GraphQL `accessTokenPermissions` → every permission with `name`, `action`, `resource`/`resourceName`/`resourceDescription`, `category`/`categoryName`, `description` and `boundaries` (`PROJECT`, `GROUP`, `USER`, …). Answered anonymously; on 2026-11-24: 686 permissions in 26 categories (Repository has 21). Marked **"Status: Experiment"** (introduced 18.6). | **measured** (anonymous query against gitlab.com from the dev sandbox) |

## Decision

### New bounded context `credentialaccess` (same hexagonal shape as `networkaccess`)

- **Domain**: `CredentialRequest` (sandbox, provider, resource, requested permissions, expiry,
  reason) → `SandboxCredential`, **one per sandbox and provider** (user, 2026-11-24): the token's
  current scope (a set of resource → permissions), its expiry, the provider token id, the secret
  handle, a generation counter, state `active|expired|revoked|failed`. A request asks for a scope
  to be **added**; an approval yields the next generation of that one credential. The **token
  value is never part of the domain**: the adapter mints it and pipes it straight into
  `sbx secret set-custom --value-stdin`; the daemon keeps only the provider's token id for
  revocation.
- **More rights = rotation, never a second token** (user, 2026-11-24; providers may cap the number
  of tokens): on approval the daemon mints a token for the whole new scope (current ∪ approved
  addition), overwrites the sandbox's secret with it under the **same placeholder and env var**,
  and only then revokes the previous token. Mint before revoke: a failed mint or attach leaves the
  old token working (a failed attach revokes the new one); the brief overlap is two tokens, never
  more. For the agent nothing changes but the rights - `GITLAB_TOKEN` stays the same placeholder.
  The scope is recomputed from the current generation **at approval time**, so two pending
  requests of one sandbox cannot overwrite each other. A denied request leaves the token as it is.
  The same rotation serves narrowing (the human removes rights in the credentials view) and
  expiry; revoking the last right revokes the token and removes the secret.
- **Driven port `CredentialProvider`** (`mint(scope, expiry) → MintedToken`, `revoke(tokenId)`,
  `describe(resource)`, `catalog()` → the permissions this provider can grant); first adapter
  **GitLab** with **one strategy: fine-grained personal access tokens of the user**
  (fact 5; project access tokens are Premium-only on gitlab.com). Token named
  `goversbx-<sandbox>-<generation>`, `access: selected_memberships` with one `granular_scopes`
  entry per approved project or group carrying exactly its approved permissions, `expires_at` =
  the day after the approved expiry (fact 8), the exact expiry enforced by the daemon's revoke.
  Project/group access tokens stay a possible second strategy for self-managed or Premium.
- **The permissions are the provider's own** (user, 2026-11-24): the agent requests GitLab's
  fine-grained permissions (`download_code`, `push_code`, …) directly, not a coarser goversbx set,
  so it can ask for exactly what the task needs. The catalog is the closed set: a permission outside
  it is refused before a human sees the request (GitLab itself answers an unknown id with a 500,
  fact 5). **Source: GitLab's GraphQL `accessTokenPermissions`** (fact 10), fetched by the daemon
  and cached; a permission's `boundaries` decide whether it can be granted on a project or a group.
  The query is an "Experiment" in GitLab, so its shape is pinned by a contract test against a
  recorded answer and checked by the opt-in e2e against gitlab.com.
- **Driven port `SandboxSecretPort`**: `attach(sandbox, hosts, envVar, value)` /
  `detach(sandbox, handle)` over `sbx secret set-custom/rm --sandbox`.
- **No configuration before first use** (`docs/vision.md`): the daemon finds `glab` on the host and
  takes its host and token (fact 9). Without `glab`, the first credential request shows a one-time
  form in the dashboard (GitLab URL, token source: a command such as `glab …` or `op read op://…`)
  and stores the answer in the host config (`~/.config/goversbx/`, never in a workspace). The
  admin credential is resolved per call from that source and dropped. Hard limits (max expiry 7
  days) are built in, not configured.

### MCP surface (the `goversbx` kit, existing endpoint)

- `request_credential(provider, resource, permissions[], reason, expiresInHours?, timeoutSeconds?)`
  asks for an addition to the sandbox's credential → `Approved - GITLAB_TOKEN (placeholder) is now
  valid until … for acme/shop: download_code, push_code; acme/docs: download_code` (the whole
  current scope) / `Denied` / `pending + requestId`. An unknown permission is refused with a
  pointer to `list_credential_permissions`; permissions the sandbox already holds are answered at
  once without a request.
- `list_credential_permissions(provider?, category?, resource?, query?)` - **progressive
  disclosure** along the catalog's own structure (fact 10), so it never has to sit in the agent's
  context as a whole: no arguments → the providers; `provider` → its categories (GitLab: 26, e.g.
  Repository, CI/CD, Project Planning) with one line each; `+ category` → its resources (Repository:
  Code, Commit, Branch, …) with their description; `+ resource` → the permissions with GitLab's
  description and whether they work on a project, a group or both (Code: `download_code` "pull/clone
  via Git", `push_code` "push via Git", `read_code`); `query` → the permissions matching a task
  ("push", "merge request comment"). Small answers, no paging through hundreds of entries.
- `check_credential_status(requestId)`; `list_credentials()` (what this sandbox holds, no values).
- **Skill + agent-context text: how to get what you need, not what exists** - when to ask (401/403
  from a provider, missing token), the narrowest-first rule (find the permissions with
  `list_credential_permissions`, request only those, ask again later rather than ahead), how to use
  the placeholder (`GITLAB_TOKEN` for `glab`/API calls with `PRIVATE-TOKEN`/`Authorization: Bearer`;
  git: see slice 2). No permission list in the skill.

### Dashboard

One row per request, showing the **resulting token**: what the sandbox already holds and what the
request adds (marked new), provider, resource (project or group, verified with `describe`), the
new permissions as checkboxes (human can untick), the reason, and one expiry for the whole token
(max 7 days from now; default: the current expiry when the sandbox holds a credential - a default
never extends held rights, slice 1's security review - else the requested hours, default 8 h; a
later expiry is the human's explicit choice, marked when it extends rights the sandbox already
holds). On approval it shows the minted token's id/expiry (never the value). A "Credentials" view
lists each sandbox's credential with **Remove** per right and **Revoke** for all. Network: if the
provider host is not yet granted to the sandbox, the same approval also grants it (one decision).

### Lifecycle

- Expiry: one expiry per token. At expiry the daemon revokes the token and removes the sbx secret
  (default 8 h, max 7 days, nothing permanent); GitLab's date-level `expires_at` is the backstop
  if the daemon is down at that moment.
- Sandbox gone (`sbx ls` no longer lists it, or `sbx env rm`): revoke token + remove secret.
- Daemon restart: the credential persisted (scope, token id, generation, expiry, sandbox - no
  value) in the state dir, owner-only, like `sandbox-registrations.json`; on start, reconcile
  against `sbx ls` and the provider, and revoke a token of an unfinished rotation (minted, never
  attached) by its name.
- Audit: every mint/rotation/revoke logged with sandbox, scope before and after, approver.
- **The placeholder is a fixed literal, not an env var that appears later** (fact 2: `--env` does
  not reach a running sandbox). Same pattern as the identity header: one hardcoded literal per
  provider, known to the kit, registered per sandbox with `set-custom --sandbox`. The tool answer
  states it; whether the kit also exports it as `GITLAB_TOKEN` from create on (glab in the sandbox
  would then send it before any grant) is settled in slice 1's spec.

### Git over HTTPS (fact 3) - settled by the spike

Basic with the placeholder as the password works end to end: the sbx proxy substitutes inside the
Basic payload, GitLab accepts the fine-grained PAT as the git password, clone and push succeed
from the sandbox. Bearer and `PRIVATE-TOKEN` headers are refused by GitLab for git, and the
`credential@1` mixin fallback is not needed. What remains is making git use it without the agent
building headers: slice 2 sets a git credential for the GitLab host in the sandbox (username
`oauth2`, password the placeholder), so a plain `git clone/push https://gitlab.com/...` works once
the sandbox holds the right permission.

## Threat model additions (`docs/threat-model.adoc`)

- The agent chooses the *request*, never the grant: permissions must be in the provider's catalog,
  the resource must exist and be visible to the user (`describe`), expiry is capped, and the human
  can untick any permission.
- Identity is the proxy-substituted sandbox name (existing F-entries) - a sandbox cannot request on
  behalf of another.
- The minted token never touches the sandbox, the daemon log, argv, or the state file.
- The admin credential is **the user's own token** (user decision): a compromise of the daemon
  process is a compromise of the user's GitLab account. Document it; a dedicated account stays the
  recommendation for anyone who can afford one.
- Minted tokens act **as the user**: pushes and API calls appear under the user's name, limited by
  the token's permissions and the user's own access (fact 5). The audit trail is the token name and
  goversbx's own log.
- Resource names in requests are displayed escaped and verified against the provider
  (`describe`) before the human sees them, so a look-alike name cannot trick the approver.

## Slices

0. **Spike - done 2026-11-24** (`scripts/diagnose-gitlab-credentials.sh` on the user's host: sbx
   0.54.0, glab 1.131.0, gitlab.com Free, a private scratch project; plus an anonymous GraphQL
   query from the dev sandbox). Results are in facts 2, 3, 5, 9 and 10: a fine-grained PAT can be
   minted with glab's OAuth token and revoked; git works through the proxy with the placeholder as
   Basic password; rotation under the same placeholder works live; `--env` does not reach a running
   sandbox; the catalog comes from GraphQL. Not exercised: glab's OAuth refresh, a group-scoped
   token.
1. **GitLab API access**: context, `glab` detection + one-time dashboard setup, fine-grained PAT
   mint/rotate/revoke (one token per sandbox), `set-custom --value-stdin` attach, MCP tools incl.
   `list_credential_permissions`, dashboard row + approval with narrowing, expiry revoke, contract
   tests against a fake GitLab + `FakeSbx`, e2e against gitlab.com (opt-in knob).
2. **git over HTTPS**: a git credential for the GitLab host in the sandbox (Basic, `oauth2` +
   placeholder, fact 3); skill text.
3. **Revocation & reconciliation**: credentials view (remove a right = rotation, revoke all),
   sandbox-gone cleanup, restart reconcile, audit log.
4. (candidate) project/group access tokens as a second GitLab strategy (self-managed, Premium);
   (candidate) GitHub App installation tokens as second provider.

## Decisions (user, 2026-11-24)

1. **GitLab**: gitlab.com, Free tier. Consequence: fine-grained PATs instead of project access
   tokens (facts 4, 5).
2. **Admin credential**: the user's own token, from `glab` on the host.
3. **Expiry**: default 8 h, maximum 7 days, no "permanent for this sandbox".
4. **Scope of a grant**: one project or one group per request.
5. **Name**: `request_credential`, its own tool next to `request_network_access`.
6. **Configuration** (raised on 2026-11-24 against `docs/vision.md`): auto-detect `glab`, otherwise
   the dashboard asks once.
7. **Narrowest grant, progressive discovery** (2026-11-24): the agent requests the provider's own
   fine-grained permissions; it finds them through `list_credential_permissions`, step by step, not
   from the skill. The skill only says how to get what the task needs.
8. **One token per sandbox** (2026-11-24): more rights mean a new token for the whole scope and
   the old one revoked, not a second token - providers may cap the number of tokens. Mint before
   revoke, same placeholder; one expiry per token, the dashboard marks when an approval extends
   rights the sandbox already holds.

## Open questions

- None. The two left for slice 1's spec were decided there (2026-11-24): the daemon reads the
  user's token and calls GitLab over HTTP, refreshing through glab (slice-1 P1); the kit does not
  export `GITLAB_TOKEN` (slice-1 P2).
