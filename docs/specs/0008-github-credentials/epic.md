# Epic 0008: credential requests for GitHub

Status: draft (2026-11-25; the user answered the open questions the same day, see "Decisions") -
option 1 (the user's own GitHub App, installation tokens). Nothing implemented, nothing measured;
the spike follows after 0.7.0, before Atlassian (epic 0007). Builds on epic 0004: the
`credentialaccess` context, the four MCP tools, the dashboard, one token per sandbox (rotation),
the catalog-based progressive listing and the incarnation rule are reused as they are; GitHub is a
second `CredentialProvider`.

## Problem

The GitLab wall again, on GitHub: an agent that should clone a private repo, push a branch, open a
pull request or read CI logs has no credential, or - common with sbx - the sandbox gets the user's
whole `gh auth token` through sbx's built-in `github` secret, i.e. everything the user can do on
GitHub, for as long as the sandbox lives.

## Goal

`request_credential(provider: "github", resource: "owner/repo", permissions: ["contents:write",
"pull_requests:write"], ...)` works like GitLab: the narrowest permissions found through
`list_credential_permissions`, a human approves or narrows, the sandbox gets a token for exactly
those repositories and permissions behind a placeholder, rotated on every change, gone at expiry.

## Building blocks (research 2026-11-25, not measured)

| # | Fact | Status |
|---|---|---|
| G1 | **No API creates fine-grained personal access tokens** - UI only. The user's `gh` token (OAuth) is broad. So the GitLab way (mint a fine-grained PAT with the user's token) does not exist on GitHub. | GitHub docs, community; **verify** |
| G2 | **GitHub App installation tokens**: `POST /app/installations/{id}/access_tokens` with `repositories`/`repository_ids` and `permissions` - any **subset** of what the installation was granted; the token **expires after 1 hour**, can be revoked early (`DELETE /installation/token`). Needs the app's private key (JWT) on the host. | docs.github.com (REST apps, "Authenticating as a GitHub App installation"); **verify** |
| G3 | A GitHub App can be created in one step from a browser with the **manifest flow** (`POST https://github.com/settings/apps/new` with a manifest, then `POST /app-manifests/{code}/conversions` returns id, private key, webhook secret). The app is then installed on chosen repositories or an org. | docs.github.com; **verify** - this is what could make setup a dashboard click |
| G4 | Actions through an installation token appear as the app (`<app>[bot]`), not as the user; git commits keep the author from git config, the push is made by the app. | docs; **verify** |
| G5 | git over HTTPS takes an installation token as Basic password with username `x-access-token`; the REST API takes `Authorization: Bearer`. The sbx proxy substitutes inside Basic (epic 0004 fact 3). | docs + 0004; **verify** the GitHub side |
| G6 | sbx has a **built-in `github` service secret** (`sbx secret set github [--sandbox N] [--command ... --refresh on-demand]`): it sets `GH_TOKEN`/`GITHUB_TOKEN` in the sandbox (value `proxy-managed`) and injects the real token for `api.github.com`, `github.com`, `raw.githubusercontent.com` and more. A known issue: `gh` inside the sandbox ignores the `proxy-managed` value (no `ghp_`/`gho_` prefix). | docs.docker.com "Manage credentials", sbx issues; **verify** per-sandbox scope, live update, `--command` refresh, precedence over a global `github` secret |
| G7 | The catalog: a GitHub App's permissions are named (`contents`, `pull_requests`, `issues`, `actions`, `workflows`, `metadata`, ...) with levels `read`/`write`/`admin`, grouped as repository / organization / account permissions; what an installation actually has comes from `GET /app/installations/{id}` (`permissions`). | docs; **verify** |

## Options

1. **The user's own GitHub App, created by goversbx through the manifest flow** (G3): one click in
   the dashboard creates it with a broad but bounded permission set, the private key lands on the
   host (state dir, owner-only - or the OS keychain), the user installs it on the repositories or
   orgs goversbx may ever hand out. Every request then mints an installation token for the
   requested repositories and permissions only (G2). Tokens act as the app (G4).
2. **One app shipped by goversbx** - not possible: an app's private key cannot be shared, whoever
   holds it can mint tokens for every installation of that app.
3. **User access tokens of a GitHub App** (device flow, 8 h, refreshable): they act as the user but
   cannot be narrowed per request below the app's permissions and the user's access - closer to
   the broad `gh` token.

Only option 1 matches the guarantee "minted for one resource, with an expiry, for one sandbox".

## How it would fit epic 0004

- `GitHubAppProvider implements CredentialProvider`: `catalog()` from the installation's
  permissions (G7) - the agent can only ask for what the installation has; `describe("owner/repo")`
  via the installation's repository list; `mint(scope, expiresAt)` = installation token for the
  scope's repositories and permissions; `revoke` = `DELETE /installation/token`.
- **One hour lifetime** (G2) vs. epic 0004's 8 h default: the daemon re-mints before the hour is over
  and rotates under the same placeholder (decision 8's mechanism, measured in the 0004 spike), until
  the approved expiry - or sbx refreshes it itself through `--command` (G6, to measure).
- Permissions in the catalog are `name:level` (`contents:read`); a request for `contents:write`
  implies read.
- git: username `x-access-token` instead of `oauth2` in the kit's credential helper (0004 slice 2).

## Decisions (user, 2026-11-25)

1. **github.com only.**
2. **The user's own repositories and orgs** - the app is installed wherever the user wants it; an
   org owner may have to approve the installation.
3. **One click in the dashboard creates the app (manifest flow, G3); its private key goes into
   the macOS keychain.** Spike: a way to write and read the key without it ever being in argv
   (`security add-generic-password -w <value>` puts it in argv; stdin or the Security framework
   instead), and what a non-macOS host does (state dir, owner-only, as the fallback).
4. **Permission ceiling broader, including `workflows:write`.** Risk, named here and to the user:
   a sandbox holding `workflows:write` (plus `contents:write`) can change a CI workflow that then
   runs with the repository's Actions secrets - an exfiltration path beyond the token itself.
   Mitigation in the design: the dashboard marks `workflows:write` (and anything `admin`) as
   high-risk on the approval row, and it is never part of "approve all" from a notification.
5. **Where the token lives in the sandbox is measured in the spike**: sbx's built-in `github`
   service per sandbox (G6) against a goversbx placeholder via `set-custom` - per-sandbox scope,
   live update, the 1-hour refresh (`--command ... --refresh on-demand` or daemon rotation),
   precedence over a global secret, and what `gh` inside the sandbox does with each.
6. **A global sbx `github` secret is warned about in the dashboard**; GitHub requests still work.
7. **After 0.7.0, before Atlassian.**

## Open questions

- None for the design before the spike; the spike settles decision 5 and G1-G7.
