# Epic 0007: credential requests for Atlassian Jira and Confluence

Status: draft (2026-11-24) - the user answered the open questions the same day (see "Decisions"):
option 1 (OAuth app, user's own account, action scopes). Nothing implemented, nothing measured;
the spike follows after 0.7.0. Builds on epic 0004 (credential requests, GitLab first), whose
`credentialaccess` context, MCP tools, dashboard, one-token-per-sandbox rotation and placeholder
handling it reuses as they are.

## Problem

The same wall as epic 0004, on the user's other daily systems: an agent that should read a Jira
issue, comment on it, move it, or read and update a Confluence page has no credential. Today the
choice is again "stop" or "paste a broad personal token into the sandbox".

## Goal

`request_credential(provider: "jira" | "confluence", resource, permissions[], reason, …)` works
like GitLab in epic 0004: the agent finds the narrowest permissions through
`list_credential_permissions`, the human approves or narrows, goversbx gives that one sandbox an
expiring credential behind a placeholder, rotates it when rights change and removes it at expiry
or when the sandbox is gone.

## What is different from GitLab (research 2026-11-24, not measured)

| # | Finding | Source / status |
|---|---|---|
| A1 | Atlassian Cloud API tokens are **user tokens**; "API tokens with scopes" exist (expiry 1-365 days, scopes like `read:jira-work`), but are created **only in the UI** (id.atlassian.com). Atlassian staff on the developer forum: "there is not an API for generating API tokens". | support.atlassian.com, community.developer.atlassian.com; **verify** |
| A2 | **Scopes limit actions, not resources**: there is no per-project or per-space restriction on a token; it inherits the account's Jira roles and Confluence space permissions. | Atlassian docs and community; **verify** - this is the gap to GitLab's fine-grained PATs |
| A3 | Scoped tokens must call the platform gateway `https://api.atlassian.com/ex/jira/{cloudId}/…` / `…/ex/confluence/{cloudId}/…`, not `<site>.atlassian.net`. | support.atlassian.com; **verify** |
| A4 | **Service accounts** (Atlassian Administration → Directory) can hold scoped API tokens or OAuth 2.0 credentials. The admin "API Access" REST API lists and revokes service-account tokens (`GET`/`DELETE …/orgs/{orgId}/service-accounts/{id}/api-tokens`); a **create** operation was not found. Plan/edition requirements unclear. | developer.atlassian.com (API Access REST API); **verify** |
| A5 | **OAuth 2.0 (3LO)** apps (registered in the developer console) get access tokens of about one hour plus refresh tokens, with classic and granular scopes - again not limited to a project or space. | developer.atlassian.com; **verify** lifetime, refresh rotation, whether a refresh can request fewer scopes |
| A6 | Basic auth (`email:token`) and Bearer both reach Atlassian through the sbx proxy's substitution (epic 0004 fact 3: sbx substitutes inside Basic since 0.32.0). | sbx side measured in epic 0004; Atlassian side **verify** |

## Options

1. **OAuth 2.0 (3LO) app, daemon as the client.** The user authorizes the goversbx app once in
   the browser (one dashboard click - no config file); the daemon keeps the refresh token on the
   host and puts a short-lived access token behind the sandbox's placeholder, refreshing and
   rotating it before the hour is over (epic 0004's rotation, fact 2 there). Action scopes per
   request, if a refresh can narrow them (A5); **no project/space limit** (A2). Needs a registered
   Atlassian app: shipped with goversbx (its client secret cannot be secret in a local tool - PKCE?)
   or registered by each user (configuration before first use, against `docs/vision.md`).
2. **Service account + scoped API token.** Narrow by giving the service account only the projects
   and spaces it needs - that is per-account, not per-request, and needs an org admin. Only usable
   if A4 has a create operation; otherwise the human creates the token in the UI and goversbx only
   attaches, expires and revokes it.
3. **The daemon as a filtering gateway.** The sandbox talks to Jira/Confluence through the daemon
   (or a proxy it controls), which holds the real credential and allows only the approved projects,
   spaces and operations. The only option that gives per-resource scoping (the guarantee "minted
   for one resource" in `docs/vision.md`), and the largest: an HTTP proxy that understands the
   Jira and Confluence REST paths it filters.
4. **Data Center/Server**: personal access tokens can be created over REST
   (`/rest/pat/latest/tokens`, with expiry) but carry the user's full permissions. Only relevant if
   the target is not Cloud.

## Decisions (user, 2026-11-24)

1. **Atlassian Cloud, several sites** (`<site>.atlassian.net`, one OAuth authorization can cover
   several sites of the user - the resource is then site + project/space).
2. **Action-level scoping is enough** (Atlassian scopes such as `read:jira-work`, valid for every
   project and space the account can see) - no filtering proxy (option 3 dropped).
3. **The user's own account through an OAuth 2.0 (3LO) app** (option 1); the daemon refreshes and
   rotates the short-lived access token behind the placeholder.
4. **goversbx ships one registered Atlassian app** - no registration per user. Open for the spike:
   whether a desktop/native client works without a client secret (PKCE) or the secret ships in
   the binary (then it is not a secret, and the threat model has to say so).
5. **After 0.7.0**.

## Open questions

- For the spike: A1-A6 above, PKCE for the shipped app, whether a refresh can narrow scopes, and
  how several sites appear in one authorization (`accessible-resources`).
