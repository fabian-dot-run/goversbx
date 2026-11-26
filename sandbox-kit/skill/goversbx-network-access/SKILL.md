---
name: goversbx-network-access
description: Request outbound network access to a new host, or a GitLab credential (token), from inside this sandbox, with a human approving or denying the request. Use this whenever the sandbox proxy blocks a request - an HTTP 403 such as "Approval required for <host>" or "Blocked by network policy ... no matching allow rule" - or before reaching a host you know is not allowed yet. Use it instead of telling the user to run `sbx policy approval ...` or `sbx policy allow ...` themselves, and instead of giving up or retrying blindly. Also use it when GitLab answers 401/403 or a GitLab task needs a token - never ask the user to paste one.
---

# Requesting network access

This sandbox restricts outbound network access by default. When you hit a blocked request (for
example a `403` from the sandbox proxy), or you already know you'll need to reach a host that
probably isn't on the allow list, use the `goversbx-network` MCP server instead of giving up or
looping on retries - and instead of asking the user to approve it with `sbx policy approval ...` /
`sbx policy allow ...` on their host. This tool *is* that approval path: it reaches the human, waits
for the decision and applies it. The generic "When a request is blocked" guidance in the sandbox's
`CLAUDE.md` is the fallback only for when this tool is unavailable.

goversbx can't help with `Blocked by org policy` or `Blocked by local rule for <host>` (deny rules
win over any approval) - for those, follow the sandbox's own guidance.

## Tools

The server provides two network tools (below) and four credential tools (see "Credentials (GitLab)"). Depending on your agent, they may appear with a server prefix
(for example `mcp__goversbx-network__request_network_access`) - they are the same tools.

- **`request_network_access(host, reason, timeoutSeconds?)`** — asks a human to approve or deny
  access to `host`. Give a specific, honest `reason` — it's the only context the human sees when
  deciding. This call waits up to `timeoutSeconds` (default 25, max 120) for a decision - don't
  raise it unless you know your MCP client waits longer (some give up after 30 s and lose the answer):
  - `approved` — the host is now allowed for this sandbox, permanently. Retry your original
    request.
  - `denied` — do not retry this host; tell the user it was denied and why you needed it.
  - `pending` — no decision yet. The response includes a `requestId`; wait a bit and call
    `check_network_access_status` with it rather than calling `request_network_access` again for
    the same host.

- **`check_network_access_status(requestId)`** — checks a pending request without blocking.
  Use this after a `pending` result, spaced out over a reasonable interval (seconds to low tens of
  seconds) rather than tight-looping.

If `request_network_access` responds that this sandbox's identity isn't registered yet and asks
you to retry, that's expected for a brand-new sandbox's very first call - just call
`request_network_access` again with the same arguments after a few seconds. No `requestId` was
created yet in that case, so retry the original call rather than calling
`check_network_access_status`.

## Which host to request

Request the exact hostname the failing command used, without scheme, path or port (`www.example.com`,
not `https://example.com/page`). Approval covers only that host, not its subdomains or parent: if a
site redirects (`example.com` -> `www.example.com`) or loads from other hosts, the next request is
blocked again - request that host too, with the same reason.

## When to use this vs. just retrying

- A single transient network error is not a reason to call this tool — only reach for it when the
  failure is clearly an access/policy block, or you can tell in advance you'll need a host that
  isn't part of your normal toolchain.
- Approval is a human-in-the-loop step and may take anywhere from seconds to minutes (or never, if
  no one is watching). Don't block the rest of your work on it — if the task can proceed without
  the blocked host, do that first and come back to it.
- Once a host is approved for this sandbox, it stays approved - don't re-request a host that was
  already approved earlier in the same session.

## Credentials (GitLab)

Use this when GitLab answers `401`/`403` (API, `git clone`/`push` over HTTPS) or a task needs a
GitLab token you don't have. Never ask the user to paste a token - request one here.

1. **Find the narrowest permissions** with `list_credential_permissions`, step by step: first the
   categories, then the resource types/permissions of the category that fits, or search by keyword.
   Pick only what the current task needs (e.g. reading code is not pushing code).
2. **Request** with `request_credential` for one project or group (its path, e.g. `group/project`),
   those permissions and an honest `reason`. Ask for more later when a later step needs it - each
   approval adds to what this sandbox holds. A `pending` answer works like network access: follow
   it with `check_credential_status(requestId)`. `list_credentials` shows what you hold and until when.
3. **Use the placeholder from the answer** in place of the token - you never see the real value;
   the sandbox proxy swaps it in:
   - API (at the API URL the answer names): `PRIVATE-TOKEN: <placeholder>` or
     `Authorization: Bearer <placeholder>`.
   - git over HTTPS: just use plain `https://<instance>/<group>/<project>.git` URLs
     (`git clone`, `fetch`, `push`) - the sandbox's git already answers with username `oauth2` and
     the placeholder. Never put the placeholder into a remote URL, `.git/config` or a `-c` header:
     the workspace is the user's checkout.

Tokens expire (default 8 h); after an expiry or a `denied`, tell the user instead of retrying. If
the answer says credentials are unavailable (daemon not in real mode, GitLab not set up), pass
that on to the user.
