# Epic 0006: the goversbx endpoint through sbx's MCP gateway

Status: decided in principle (user, 2026-12-04): goversbx moves to the gateway, and from the next
version it works only with sandboxes in static MCP mode. Spike measured 2026-12-04 on sbx 0.55.0
(nested dev sandbox). Slice 1 is a draft: [`slice-1.md`](slice-1.md).

## Why now

sbx 0.55.0 (2026-11-30) broke sandbox identity. goversbx registered its endpoint in each agent
(`http://host.docker.internal:8787/mcp`) with a placeholder header that the sbx proxy substituted
per sandbox (`sbx secret set-custom`). Two changes in 0.55.0 end that:

- **No substitution over plain HTTP.** Custom secrets are substituted only on HTTPS requests,
  also towards `host.docker.internal` (docker/sbx-releases#931 asks for an opt-in, open).
- **Header binding.** A custom secret is substituted only in headers bound with `--header` or
  listed in `secret.custom.defaultHeaders`; `X-Goversbx-Sandbox-Name` is neither. Fixable alone
  (`--header`, rejected locally by sbx <= 0.54.1), but useless without the first point.

Result on 0.55.0: registration "succeeds", every call still carries the raw placeholder, the agent
is told to retry forever.

HTTPS to the daemon is not a way out: the proxy verifies the daemon's certificate against the
host's trust store (a self-signed one gives 502) and presents the sandbox a certificate for
`localhost` when it asked for `host.docker.internal` (curl refuses it without `-k`).
**Decided (user, 2026-12-04): installing a CA on the host is not an option.**

The original reason for this epic still holds too: the gateway is wired into every agent sbx
supports, so the per-agent sections of `register-mcp.sh` can go.

## What still does not work

The gateway calls upstream from the **host**; nothing a sandbox sends is substituted. One shared
registration therefore carries no identity (epic 0003 D8, unchanged on 0.55.0). A `command`
server learns nothing about its sandbox either: its process gets sandboxd's environment, no
sandbox name (E6).

## What works: one registration per sandbox

```
sbx mcp add goversbx-<sandbox> --url http://127.0.0.1:<port>/mcp --skip-ssrf-check \
    --header 'X-Goversbx-Sandbox-Name: ${token}'
sbx secret set mcp:goversbx-<sandbox>:token      # value on stdin, global scope, host only
sbx mcp load goversbx-<sandbox> --sandbox <sandbox>
```

Identity is "which registration is attached to which sandbox", decided on the host by the daemon.

## Evidence (sbx 0.55.0, real sandboxes, the server logged what arrived)

| # | Measured | Result |
|---|---|---|
| E1 | Two sandboxes, two registrations, one endpoint | each call carries its own sandbox's token; plain HTTP to `127.0.0.1` is fine (host-side call) |
| E2 | `sbx mcp load` into a running sandbox | tools visible at once, no restart |
| E3 | **Dynamic** sandbox with nothing loaded calls `mcp-add goversbx-<other>` | attached, calls arrive with the other sandbox's token - **forgery** |
| E4 | Dynamic sandbox with its own registration loaded does the same | refused only because the tool names collide; the gateway had already connected with the other token |
| E5 | **Static** sandbox (`--static-mcp <name>`, or `--static-mcp none` + `sbx mcp load`) | no `mcp-find`/`mcp-add`/`mcp-config-set`; `mcp-exec` reaches only attached servers |
| E6 | `command` server from an environment file | its process sees no sandbox name or id |
| E7 | `sbx env create`: no `--static-mcp` flag, no `sandboxOptions` field. Without `mcp.servers` | **dynamic** |
| E8 | `sbx env create` with one `mcp.servers` entry (`url`) | **static**, that server attached |
| E9 | E8, then unload the declared server and load another | `sbx inspect` reports **dynamic** (docs: the agent gets discovery after the next sandboxd restart). A named static set must never become empty |
| E10 | E8, declared server kept, per-sandbox registration loaded next to it (different tool names) | static, both attached; unchanged after `sbx env run --detach` (reconcile), `sbx stop`, `sbx daemon restart`, start |
| E11 | Two servers with the same tool name in one sandbox | second load refused ("collides with an existing tool") |
| E12 | A sandbox that attached a foreign registration (E3) | `sbx inspect <thief> --format json` lists it in `mcp_servers`; `sbx ls --format json` has no MCP fields |
| E13 | `sbx mcp rm` | keeps the header secret and its `:endpoint` record; both need `sbx secret rm` |
| E14 | Header secret set/changed after a gateway connected (sbx docs and CLI warning) | not picked up until the sandbox or sandboxd restarts |

Measured later for slice 1 (2026-12-09, M1-M5 in [`slice-1.md`](slice-1.md)): the anchor in the user
defaults, `sbx kit add` on a registered sandbox, name rules, `tools/list_changed` at the gateway.
Not measured: macOS host, sbx 0.54.x (it has `--static-mcp`, `mcp load`, `--header` in its help),
a real agent turn reacting to `tools/list_changed`, organization MCP policies.

## Answers to the spike's questions

1. **Can a sandbox attach a registration that is not its own?** Dynamic: yes (E3). Static: no
   (E5). Hence static only. The hole that remains: registrations are host-global, so *any* dynamic
   sandbox on the machine - also one goversbx never touched - can attach `goversbx-<victim>`. It
   cannot gain access for itself (approvals and credentials are applied to the victim sandbox), but
   it can ask in the victim's name and read the victim's request state. The daemon can see it (E12)
   and must refuse; see slice 1.
2. **Does the header secret arrive per sandbox?** Yes (E1), with the local gateway.
3. **Registration without `goversbx run`?** An anchor entry in the user defaults (E8, E10) makes
   every `sbx env` sandbox static and gives it one tool that triggers registration.
4. **Lifecycle.** Loaded servers and static mode survive reconcile, stop/start and a sandboxd
   restart (E10). Removing a sandbox leaves registration and secret behind (E13): the daemon cleans up.
5. **What the user sees.** One `goversbx` anchor and one `goversbx-<sandbox>` row per sandbox in
   `sbx mcp ls`; agents see the tools through their `mcp-gateway` server.

## Decision

- goversbx's tools reach a sandbox through the sbx MCP gateway, one registration per sandbox.
- Only static sandboxes are served. Breaking, accepted (user, 2026-12-04).
- No CA on the host, no TLS endpoint.
- The direct endpoint in the agent's own config and the identity custom secret go.

## Slices

1. [`slice-1.md`](slice-1.md) - identity through the gateway, static only (the breaking release).

## Not part of this

MCP servers for other services through the gateway (a project's own `sbxenv.yaml` business), and
credentials: GitLab tokens keep using `sbx secret set-custom` - HTTPS and default headers, not
affected by 0.55.0 (not re-measured).
