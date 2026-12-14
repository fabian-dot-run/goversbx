# Slice 1: sandbox identity through the sbx MCP gateway, static sandboxes only

Status: implementing - accepted by the user 2026-12-09 with all five proposals as written; M3 and
the agent half of M2 need a host run before the release · Epic: [`epic.md`](epic.md) (evidence
E1-E14) · Ships with: 0.8.0 (breaking)

## Problem

On sbx 0.55.0 no sandbox can be registered: the proxy no longer substitutes the identity
placeholder on the plain-HTTP call to the daemon (epic, "Why now"). Every goversbx tool call ends
in "registering it now, please retry".

## Scope

1. The daemon gives each sandbox its own gateway registration `goversbx-<sandbox>` whose header
   carries that sandbox's token as a host-side secret, and loads it into that sandbox.
2. Only sandboxes in static MCP mode are served; a dynamic one is refused with the reason.
3. The user defaults make every `sbx env` sandbox static (anchor entry).
4. The daemon refuses a token whose registration is attached to any other sandbox.
5. The kit stops registering an endpoint in the agents; the identity custom secret goes.
6. Release notes that state restrictions, reasons and changes plainly (text below).

## Contract (proposal)

- **P1 - registration.** For sandbox `N` (incarnation id from `sbx ls`): mint the token as today,
  `sbx mcp add goversbx-N --url http://127.0.0.1:<sandboxApiPort>/mcp --skip-ssrf-check --header
  'X-Goversbx-Sandbox-Name: ${token}'`, `sbx secret set mcp:goversbx-N:token` (value on stdin),
  `sbx mcp load goversbx-N --sandbox N`. Order matters (E14): the secret is stored before the load.
  Token -> incarnation stays in `sandbox-registrations.json`; `resolveSandbox` is unchanged.
  *2026-12-09:* every call carries `--no-input`, `secret set` also `--force` (overwriting asks
  otherwise). The sequence is repeatable (M6); a re-registration drops the sandbox's older token.
- **P2 - static guard.** Before `load`, `sbx inspect N --format json` must say
  `mcp_mode: "static"`. Otherwise nothing is registered and the answer names the fix (recreate with
  `goversbx run`). A sandbox found dynamic later (E9) is refused the same way.
- **P3 - anchor.** `goversbx setup` keeps, next to its kit entry in `~/.sbxenv.yaml`, one
  `mcp.servers` entry `{name: goversbx, url: http://127.0.0.1:<port>/mcp/setup}`. It makes every
  `sbx env` sandbox static (E8) and is never unloaded (E9). The endpoint carries no identity and
  offers one tool, `goversbx_setup`: it runs today's `registerAnyUnregisteredSandboxes()` and
  answers "the goversbx tools appear in a moment / this sandbox cannot be served because ...". Its
  tool name differs from the real tools (E11). This keeps "works with plain `sbx env run`".
- **P4 - foreign attachment check.** On every tool call resolved to sandbox `N`, the daemon
  inspects the other sandboxes (`sbx ls`, then `sbx inspect` each, E12). If `goversbx-N` is in
  another sandbox's `mcp_servers`, the call is refused, nothing is created, and the dashboard shows
  which sandbox holds whose registration and the command to remove it
  (`sbx mcp unload goversbx-N --sandbox <other>`). Tool calls are human-paced; the cost is one
  `sbx inspect` per sandbox per call.
  *2026-12-09:* the *running* other sandboxes are inspected (a stopped one cannot call), plus the
  caller itself for its mode (P2). `check_network_access_status` takes a request id and no identity,
  as before, and is not part of the check.
- **P5 - listener.** The sandbox-facing listener binds `127.0.0.1` by default
  (`GOVERSBX_SANDBOX_API_BIND`): only the gateway on the host calls it. The kit's network rule for
  the daemon port and the args `daemonHost`/`daemonPort` go.
- **P6 - kit.** `register-mcp.sh` loses every MCP section (claude, opencode, pi, omp, agy) and
  removes an entry `goversbx-network` it wrote earlier. It keeps the skill link, the `CLAUDE.md`
  rule (reworded: the tools come through `mcp-gateway`) and the git credential helper. Skill and
  rule name the tools without a server prefix.
  *2026-12-09:* sbx wires its gateway only into the agents it supports itself. For pi, oh-my-pi and
  Antigravity the script registers the gateway instead (`$MCP_GATEWAY_URL`, entry `mcp-gateway`),
  so they keep the tools.
- **P7 - launcher.** `goversbx run` is unchanged in shape (`sbx env create` -> register ->
  `sbx env run`). For an existing dynamic sandbox it says that it must be recreated and how.
  `goversbx upgrade` (kit add / `--exec`) refuses a dynamic sandbox with the same text; for a static
  one it registers. `goversbx setup` refuses sbx < 0.55.0.
- **P8 - cleanup.** When an incarnation is gone from `sbx ls`, the daemon runs `sbx mcp rm
  --force goversbx-N` and removes `mcp:goversbx-N:token` and `mcp:goversbx-N:token:endpoint` (E13), on its
  tick and at startup. A recreated sandbox of the same name gets a fresh registration and token.
- **P9 - removed.** `SbxCustomSecretPort` for identity, the placeholder
  `goversbx-sandbox-identity-placeholder-v1`, `GOVERSBX_IDENTITY_TARGET_HOST/_ENV_VAR/_PLACEHOLDER`.
  `scripts/diagnose-substitution.sh` goes (wrong on 0.55: the proxy masks the echoed secret).
- **P10 - lost state.** If `sandbox-registrations.json` is lost, the token a call carries does not
  resolve; the daemon registers the sandbox again and asks for a retry, as before.
  *2026-12-09:* the draft said the sandbox must be restarted (E14). M6 shows it need not: the
  repeated `sbx mcp load` makes the gateway connect with the new secret.
- **P11 - sbx version.** Only sbx >= 0.55.0 is supported; the direct endpoint for older sbx is not
  kept. `goversbx setup` checks the version (P7).

### Not in this slice

- Serving dynamic sandboxes, in any form.
- Converting an existing sandbox to static (sbx fixes the mode at creation).
- sbx < 0.55.0 (P11).

## Measurements

Measured 2026-12-09, sbx 0.55.0, nested dev sandbox, real sandboxes, a stub endpoint that logged
what arrived.

| # | Question | Result |
|---|---|---|
| M1 | Anchor in `~/.sbxenv.yaml` (not the project file): static for every project, merged with a project's own `mcp.servers`, plan asks once | **Yes.** Two projects, one without and one with its own `mcp.servers` entry: both `mcp_mode: static`, the anchor attached in both, the project's server next to it. Unloading the project's server leaves the sandbox static while the anchor stays. `sbx env create --force` does not record the approval; the next `sbx env run` in a terminal asks once, after that `plan` says "already approved". `sbx env rm` leaves the anchor registration behind (it is shared, that is wanted) |
| M2 | Do the tools appear after `goversbx_setup` without a restart? Names as seen by the agent | **Gateway side: yes.** A session open on the sandbox's gateway got `notifications/tools/list_changed` about one second after the setup call triggered `mcp add` / `secret set` / `mcp load`; `tools/list` in the same session then showed the new tool, and its call carried that sandbox's token. Names arrive without a server prefix; Claude Code (2.1.339) lists one server, `mcp-gateway`, so the agent sees `mcp__mcp-gateway__request_network_access`. **Open:** a real `claude -p` turn reacting to the notification - the inner sandbox has no Claude credentials; goes with M3 |
| M3 | macOS host: E1, E5, E10 repeated | **open** - host run |
| M4 | `sbx kit add` on a sandbox with a loaded registration | **Kept.** Container swapped, `mcp_mode` static, anchor and registration attached, incarnation id unchanged, the next call carried the sandbox's token |
| M5 | Sandbox names with characters `sbx mcp add NAME` refuses | **None.** Sandbox names: 2-63 ASCII letters, digits, hyphens, periods. Server names: letters, digits, `.`, `-`, `_`; a 79-character name was accepted. `goversbx-<sandbox>` needs no mapping |

| M6 | Registering the same sandbox again (lost state) | **Works without a restart.** `mcp add` on an existing name and `secret set --force` succeed. A changed secret alone is not picked up (E14), but the following `sbx mcp load` of the already loaded registration makes the gateway connect again: the next call carried the new token |

Found on the way: `sbx mcp rm` and `sbx secret rm` ask for confirmation and fail without a
terminal; the daemon passes `--force` / `-f` (P8). `sbx mcp add` connects to the endpoint when it
registers it, so the daemon must be listening (it is: it runs the command). `sbx inspect --format
json` prints one object with `mcp_mode` and `mcp_servers`.

### Found by the e2e suite (2026-12-09, sbx 0.55.0)

- The gateway opens a `GET` stream right after `initialize` and waits for its response headers. The
  daemon sent none until the first event, so `sbx create --static-mcp goversbx`, `sbx mcp load` and
  `sbx exec` hung. The spike's stub answered `GET` with 405 and hid this. Fixed: headers are sent
  at once.
- `sbx mcp load` of a registration does not return while a call through that registration is in
  flight. Registering inside the call that carried an unknown token (P10) blocked both. Fixed: that
  call is answered at once and the registration runs behind it.
- Lifecycle hooks: the kit's install hook does not see `$MCP_GATEWAY_URL`, the startup hook does.
  The `mcp-gateway` entry for pi, oh-my-pi and Antigravity is therefore written at startup.
- `sbx kit add` of the kit no longer asks for approval (it has no network rule any more).
- `sbx env create` refuses an anchor that was registered by hand with `--skip-ssrf-check`
  ("already registered with another definition"); without the flag it is compatible.
- Removing and re-adding the anchor with another URL makes existing sandboxes fail ("backend
  registration changed or was revoked"). A changed daemon port therefore needs new sandboxes;
  `goversbx setup` says so when it rewrites the anchor's URL.
- Without a keychain (Linux) `sbx secret set` stores under `$XDG_CONFIG_HOME`; the daemon and the
  user's sbx must see the same one.

## Scenarios

| # | Scenario | Level |
|---|---|---|
| S1 | Given a static sandbox, when it is registered, then sbx receives `mcp add` (URL on 127.0.0.1, header template), `secret set` (token only on stdin) and `mcp load`, in that order | `contract` |
| S2 | Given a call carrying a registered token, then it resolves to that sandbox incarnation; an unknown value is refused | `unit`, `contract` |
| S3 | Given a dynamic sandbox, when registration is asked for, then no sbx write happens and the answer names the reason and the fix | `unit`, `contract` |
| S4 | Given `goversbx-N` attached to sandbox `M`, when a call arrives with N's token, then it is refused, no request is created, and the dashboard lists the foreign attachment | `unit`, `contract` |
| S5 | Given the anchor endpoint, when `goversbx_setup` is called, then every unregistered static sandbox is registered and the answer says how many sandboxes cannot be served (2026-12-09: counted, not named - a sandbox is not told the names of others; names are in the dashboard and the log) | `contract` |
| S6 | Given a registered sandbox removed from `sbx ls`, then its registration and both secret records are removed; one created again under the name gets a new token | `unit`, `contract` |
| S7 | `goversbx setup` writes exactly one anchor entry next to the kit entry, idempotent, refuses sbx < 0.55.0; `run` and `upgrade` tell a dynamic sandbox's user to recreate | `launcher` |
| S8 | `register-mcp.sh` in a fake home: writes no MCP entry for any agent, removes an old `goversbx-network` entry, keeps skill, rule and git helper | `launcher` |
| S9 | The daemon restarts: a registered sandbox is served again without registering again (2026-12-09, e2e: the gateway's session with the daemon does not survive the daemon; until its next ping, every 10 s, a call fails once with the gateway's "session not found") | `contract`, `e2e` |
| S10 | Real sbx: `goversbx run`-style create with the anchor -> static; request -> approve -> host reachable; a second, dynamic sandbox attaching the first one's registration is refused (S4) | `e2e` |
| S11 | Real sbx: stop/start and `sbx daemon restart` keep the sandbox served | `e2e` |

## Release notes (text for `CHANGELOG.md`, 0.8.0)

> ### Breaking: goversbx now needs sbx 0.55.0 or newer and static-MCP sandboxes
>
> **What changes**
>
> - goversbx's tools reach the agent through sbx's own MCP gateway (the `mcp-gateway` server every
>   sbx agent already has). The kit no longer writes a `goversbx-network` entry into Claude Code,
>   opencode, pi, oh-my-pi or Antigravity, and removes the one it wrote before. For pi, oh-my-pi
>   and Antigravity, which sbx does not wire itself, it registers the gateway instead.
> - Each sandbox gets its own entry `goversbx-<sandbox>` in `sbx mcp ls`, plus one shared entry
>   `goversbx`. `goversbx setup` adds the shared entry to `~/.sbxenv.yaml`.
> - The daemon listens on `127.0.0.1` only; sandboxes no longer call it, and the kit no longer
>   opens the daemon port in the sandbox's network policy.
>
> **Why**
>
> - sbx 0.55.0 stopped putting host-held secrets into plain-HTTP requests. goversbx used exactly
>   that to tell sandboxes apart, so on sbx 0.55.0 no sandbox could be registered with goversbx
>   0.7.0 ("registering it now, please retry", forever).
> - Serving the daemon over HTTPS instead would need a certificate authority installed on your
>   machine. goversbx will not do that.
> - Through the gateway, the identity of a sandbox is decided on the host and never passes through
>   the sandbox.
>
> **Restrictions**
>
> - **Static MCP mode only.** In sbx's dynamic mode an agent can attach any MCP server registered
>   on the host - including another sandbox's goversbx entry - and act in its name. goversbx
>   therefore refuses sandboxes in dynamic mode. Sandboxes created by `goversbx run` or `sbx env`
>   after `goversbx setup` are static. In a static sandbox the agent cannot add MCP servers by
>   itself (`mcp-find`, `mcp-add`); you add them from the host with `sbx mcp load`.
> - **Existing sandboxes must be recreated.** sbx fixes the MCP mode when a sandbox is created.
>   `goversbx run` and `goversbx upgrade` say so when they meet a dynamic sandbox. What lives only
>   inside the old sandbox is lost; the workspace is not.
> - **Other dynamic sandboxes on the same machine** (for example from a plain `sbx run`) can still
>   attach a goversbx entry. goversbx detects this on every request, refuses it and shows in the
>   dashboard which sandbox holds whose entry. Nothing is approved or granted in that state.
> - **sbx 0.54 and older are no longer supported.** `goversbx setup` refuses them. Stay on
>   goversbx 0.7.0 with sbx <= 0.54.1 if you cannot update sbx.
>
> **What to do**
>
> 1. Update sbx to 0.55.0 or newer, then goversbx.
> 2. Run `goversbx setup` once.
> 3. In each project: remove the old sandbox (`sbx rm <name>`) and start again with `goversbx run`.

## Open proposals for the user

1. **P3 - anchor with a `goversbx_setup` tool** (keeps plain `sbx env run` working). Alternative:
   no tool, registration only by `goversbx run`/`upgrade` - simpler, but drops epic 0003's goal 2.
2. **P4 - detect and refuse** foreign attachments instead of ignoring the residual hole.
   Alternative: also refuse to serve anyone while *any* dynamic sandbox exists - closes the window
   before the first call, but a plain `sbx run` elsewhere would block goversbx.
3. **P11 - sbx >= 0.55.0 only.** Alternative: keep the old direct path for sbx <= 0.54.1 - two
   identity mechanisms to maintain and test.
4. **P5 - bind `127.0.0.1` by default** and drop the kit's network rule and daemon args.
5. **Version 0.8.0.**
