# goversbx

Lets an agent running inside an `sbx`-managed Docker sandbox proactively request outbound
network access to a specific host, with a human approving or denying the request from a small
local web UI. On approval, the daemon - which runs entirely outside every sandbox - shells out to
the `sbx` CLI to actually grant it (`sbx policy allow network <host> --sandbox <name>`).

The daemon also serves the MCP tools, over HTTP on `127.0.0.1`. No sandbox calls it: the tools reach
an agent through sbx's own MCP gateway (the `mcp-gateway` server sbx gives its agents), where the
daemon registers one entry per sandbox, `goversbx-<sandbox>`. Which sandbox a call comes from is
decided on the host and never passes through the sandbox - there is no process or jar running inside
the sandbox at all. This needs **sbx 0.55.0 or newer**, and goversbx serves only sandboxes in
**static MCP mode** (see "Sandbox identity").

See [`docs/plan.md`](docs/plan.md) for the full design and rationale, and
[`docs/specs/0006-mcp-via-sbx-gateway/`](docs/specs/0006-mcp-via-sbx-gateway/epic.md) for why
identity moved to the gateway in 0.8.0.

## Modules

| Module        | Runs where              | Purpose                                                             |
|---------------|--------------------------|-----------------------------------------------------------------------|
| `daemon`      | host, outside sandboxes | Everything: the approval workflow, the MCP endpoint, and sandbox-identity registration, as three bounded contexts (see below) |
| `sandbox-kit` | inside each sandbox, via sbx | one sbx v3 mixin kit for every agent (Claude Code, opencode, pi, oh-my-pi, Antigravity CLI `agy`): brings the skill and the agent instructions, and points pi, oh-my-pi and agy at the sandbox's MCP gateway |

### Inside `daemon`: bounded contexts, hexagonal layering

- `networkaccess` - the approval workflow. `domain` (entity + invariants) →
  `application` (use-case service + driven ports) → `adapter` (in-memory repository, `sbx` CLI
  adapter, admin web controller). Publishes a narrow `api` package
  (`NetworkAccessApi` + `NetworkAccessRequestView`) - the **only** thing another bounded context
  may depend on.
- `mcp` - pure MCP-protocol translation against `networkaccess.api`. Has no domain of its own by
  design; it exists purely to adapt MCP tool calls into calls on the published API.
- `sandboxidentity` - gives each sandbox its own registration in the sbx MCP gateway
  (`goversbx-<sandbox>`: `sbx mcp add`, `sbx secret set`, `sbx mcp load`) and resolves the token a
  call carries back to its sandbox. Only sandboxes in static MCP mode are registered; on every tool
  call it checks that the sandbox is still static and that no other sandbox holds its registration;
  registrations of removed sandboxes are taken out of sbx again. Registration is reactive: the
  `goversbx_setup` tool, or a call whose token `mcp` cannot resolve, goes through
  `sandboxidentity.api.SandboxIdentityApi` (the one thing `mcp` is allowed to depend on here), which
  lists every running sandbox via `sbx ls` and registers any it doesn't know yet. The admin-only
  `POST /api/sandboxes/{name}/register` registers one by name (`goversbx run` calls it right after
  creating a sandbox).

## Building

Requires a JDK on `PATH` (JDK 21+; bytecode is compiled with `--release 21` regardless of the
JDK actually running Gradle, so no JDK 21 toolchain download is needed).

```bash
./gradlew build
```

Runs the full test suite too: fast JUnit 5 unit tests for the domain/application layers, plus
`javalin-testtools`-backed integration tests that boot the real admin REST API and the real MCP
HTTP endpoint (driven by the MCP Java SDK's own client) against an ephemeral port.

## Install on macOS (Homebrew)

Apple Silicon only. The daemon is a GraalVM native binary - no JVM needed.

```bash
brew tap fabian-dot-run/goversbx
brew install goversbx
brew services start goversbx        # daemon at login (launchd); or let `goversbx run` start it
cd ~/my-project && goversbx run     # asks once for your default agent, then creates and attaches
```

Admin UI: http://127.0.0.1:8788 (or `goversbx dashboard` to open it in your browser). The installed
`goversbx` is the same launcher as `scripts/goversbx` below; it runs the native `goversbx-daemon` and
uses the kits shipped with the formula. The release tarball (`goversbx-<version>-darwin-arm64.tar.gz`)
works unpacked as is.

### Releasing

Add the version's section to `CHANGELOG.md`, bump the version (`build.gradle.kts`, the MCP server info
in `McpContext`), then push a tag `v<version>`.
`.github/workflows/release.yml` builds the native binary on an Apple Silicon runner (native-image
can't cross-compile), smoke-tests it, attaches the tarball to a GitHub release whose notes are that
changelog section (`scripts/release-notes.sh`), and updates `Formula/goversbx.rb` in the tap repo
(rendered from `packaging/homebrew/goversbx.rb.template`; its caveats link to the release notes;
setup notes at the top of the workflow). Locally, on any platform:
`scripts/package-release.sh` (uses the GraalVM in `GRAALVM_HOME`, else one Gradle finds or downloads).

### Testing the native binary

`daemon/src/binaryTest` is a black-box contract suite: it starts the daemon as a process and talks
to it only over HTTP/MCP, against a scriptable fake `sbx`. It covers the admin UI (every file, byte
for byte), the admin API and its error paths, SSE, MCP over raw Streamable HTTP (every protocol
version, both tools, schema validation, sessions), every client capability the MCP SDK knows
(generated from the SDK's own types), the official MCP Java SDK client, traffic recorded from real
Claude Code, pi and opencode (`client-fixtures/`, re-record with
`scripts/testing/record-client-fixtures.sh`), sbx failures and concurrency.

```bash
./gradlew :daemon:binaryTestJar        # against the jar (also part of ./gradlew check)
./gradlew :daemon:binaryTestNative     # against the native binary (C toolchain; GraalVM is found or downloaded)
```

native-image needs reflection/resource metadata for everything the daemon touches reflectively.
It isn't maintained by hand: `nativeCompile` depends on `nativeMetadata`, which runs this suite
against the jar under GraalVM's tracing agent and builds the binary from that trace. A code path
the suite doesn't exercise has no metadata, so it would fail only in the binary: new behavior
needs a test here.

### End-to-end suite against a real sbx

`daemon/src/e2eTest` is the end-to-end suite: it starts the daemon jar **for real**
(`GOVERSBX_SBX_DRY_RUN=false`), registers the anchor entry with sbx (`sbx mcp add ... --url
http://127.0.0.1:<port>/mcp/setup`), creates two throwaway sandboxes in static MCP mode with the
kit (`sbx create --static-mcp <anchor> --kit ...`), and makes every agent-side call from *inside*
those sandboxes, through each sandbox's MCP gateway (`$MCP_GATEWAY_URL`, the endpoint an agent's
`mcp-gateway` entry points at) - never to the daemon directly. What it has to show (spec 0006
slice 1, S10 and S11): the sbx CLI still has the shape the daemon assumes; what the kit installed;
registration -> pending request under the real sandbox name -> approval -> `sbx policy allow` ->
host reachable, and only from that sandbox; identity isolation between the two sandboxes; a dynamic
sandbox that attaches another one's registration being refused; denial; polling; the tool's
refusals; a sandbox staying served across a daemon restart, a lost registration file, stop/start
and `sbx daemon restart`; and, opt-in, real Claude Code picking goversbx on its own.

```bash
./gradlew :daemon:e2eTest                                   # sbx from PATH; report in daemon/build/reports/tests/e2eTest
GOVERSBX_E2E_SBX=/usr/bin/sbx GOVERSBX_E2E_AGENTS=claude ./gradlew :daemon:e2eTest
```

It needs a signed-in `sbx` (0.55.0 or newer), pulls images, changes sandbox policies and takes a few
minutes, so it is not part of `check`. It only registers and touches sandboxes named
`goversbx-e2e-<run>-*`, and removes them, their `goversbx-<sandbox>` entries and the entries' secrets
at the end (`GOVERSBX_E2E_KEEP=1` keeps them). An entry named `goversbx` that already exists on the
machine is left alone; the run then uses an anchor under its own name. The target hosts (`GOVERSBX_E2E_TARGET_HOST`,
default `example.org`, and `GOVERSBX_E2E_DENY_HOST`, default `example.net`) must be blocked for new
sandboxes before the run. All knobs are documented in `E2eConfig`. Logs and the daemon's state dir
land in `daemon/build/e2e/<run>/`.

It runs on the host, or inside a `--nested` dev sandbox with `docker-sbx` installed (see
`docs/status.md`, "Nested sbx dev sandbox"), which is how the agent runs it without a host round trip.
The older per-agent scripts `scripts/e2e-{claude,pi,omp,opencode}.sh` still drive the 0.7.0 path
(a direct call to the daemon from inside the sandbox) and have not been rerun since 0.8.0; their
headers say what fails.

## Quick start (repo checkout)

```bash
cd ~/my-project
scripts/goversbx run                # daemon up, user defaults checked, sandbox created via `sbx env`, agent attached
scripts/goversbx run --agent codex  # in a new project: another agent than your default
scripts/goversbx dashboard          # open the admin UI in your default browser
scripts/goversbx status | logs | stop
scripts/goversbx ls                 # every other verb is sbx's: `sbx ls`, `sbx policy ...`, `sbx env ...`
```

`goversbx run` is the whole setup of a project (sbx 0.55.0 or newer):

1. starts the daemon if it is not running (for real, `GOVERSBX_SBX_DRY_RUN=false` unless set; log and
   pid file in `~/.local/state/goversbx/`; a repo checkout builds the jar when it is missing or stale);
2. `goversbx setup`: keeps two entries in `~/.sbxenv.yaml`, sbx's user defaults: **one for the
   goversbx kit** under `kits:`, pointing at this install, and **one MCP server named `goversbx`**
   under `mcp.servers:` (the anchor, `http://127.0.0.1:<sandbox port>/mcp/setup`). The anchor is
   what makes every `sbx env` sandbox a static-MCP one, the only kind goversbx serves. The first
   time it asks which agent new sandboxes start by default, and never again. Everything else
   in that file is yours and stays byte for byte; the previous content is kept in
   `~/.sbxenv.yaml.goversbx-bak`. Because both live in the user defaults, a plain `sbx env run`
   in any project gets goversbx too. It refuses sbx older than 0.55.0;
3. `goversbx init`: writes `sbxenv.yaml` (`schemaVersion`, `workspace: .`) if the directory has none.
   An existing file is never touched - put project kits, `env`, a `name` or another `agent` there;
4. creates the sandbox with `sbx env create` (sbx shows its plan and asks; `--force` approves),
   registers it with the daemon - which adds the sandbox's `goversbx-<sandbox>` entry to sbx's MCP
   gateway and loads it, so the agent finds the tools from the start - and attaches with
   `sbx env run`. An existing sandbox is just attached; if it is in dynamic MCP mode, `run` says
   that goversbx cannot serve it and how to recreate it (`sbx rm <name>`, then `goversbx run`).

| Verb | What it does |
|---|---|
| `run [--agent A] [--name N] [--force] [-- AGENT ARGS]` | the steps above; for sbx's other flags use `goversbx env run ...` |
| `init [--agent A]` | step 3 alone |
| `setup [--agent A] [--check]` | step 2 alone; `--check` only reports (exit 2 on findings) |
| `upgrade [NAME] [--refresh] [--exec]` | adds the kit to a static-MCP sandbox that already exists and registers it (below) |
| `start`, `stop`, `status`, `logs`, `dashboard`, `version` | the daemon; `status` also says whether the user defaults are in order |
| `sbx ARGS...` | runs `sbx ARGS...` - the way to the sbx verbs goversbx has too (`run`, `stop`, `setup`, `version`, `help`), e.g. `goversbx sbx stop my-sandbox` |
| anything else | passed to sbx unchanged |

The old form `goversbx run <agent> <path>` is gone (0.6.0): `cd` into the project and run
`goversbx run`.

**Sandboxes that already exist** do not get the kit by themselves - not even `sbx env` ones, when
the kit joined `~/.sbxenv.yaml` after they were created. And sbx fixes the MCP mode when a sandbox
is created: one in dynamic mode (created before 0.8.0's `goversbx setup`, or by a plain `sbx run`)
cannot be served and has to be removed and created again - `sbx rm <name>`, then `goversbx run` in
its project; what lives only inside the sandbox is lost, the workspace is not. For a static one,
`goversbx upgrade` (in the project directory, or `goversbx upgrade <name>`) runs `sbx kit add` and
then registers the sandbox with the daemon: run it in a terminal, sbx may ask to approve the kit and
recreates the container; what is in the sandbox's home stays. `--refresh` re-applies the kit after a
goversbx update. sbx refuses `kit add` for sandboxes created before 0.51 and for ones whose original
kit is gone; for those `goversbx upgrade <name> --exec` copies the kit's files in and runs its setup
script by hand (the skill only where the agent's skills directory is writable) - it works until the
sandbox is recreated, and `goversbx run` in the project then creates a proper one. `upgrade` refuses
a dynamic sandbox either way. To remove goversbx from sbx, delete its entry under `kits:` and the
`goversbx` entry under `mcp.servers:` in `~/.sbxenv.yaml` - Homebrew has no uninstall hook that
could. `goversbx dashboard` opens the admin UI at the configured admin port and refuses if the
daemon isn't running. The daemon keeps running after a session ends - it serves every sandbox -
until `goversbx stop`. All other `GOVERSBX_*` variables below pass through.

## Running the daemon

```bash
./gradlew :daemon:shadowJar
java -jar daemon/build/libs/goversbx-daemon.jar
```

Two HTTP listeners start:

- **MCP, for the sbx gateway** — `127.0.0.1:8787` by default (`GOVERSBX_SANDBOX_API_PORT`,
  `GOVERSBX_SANDBOX_API_BIND`). Hosts the MCP endpoint at `/mcp` (the tools, called through a
  sandbox's `goversbx-<sandbox>` entry), the anchor's endpoint at `/mcp/setup` (one tool,
  `goversbx_setup`) and `/api/health`. Only sbx's MCP gateway on the host calls it; no sandbox does,
  and nothing in a sandbox's network policy opens this port.
- **Admin UI + API** — `127.0.0.1:8788` only (`GOVERSBX_ADMIN_PORT`), never exposed to a
  sandbox. Open it with `goversbx dashboard` (it carries the admin token, see below) to approve/deny
  pending requests. It updates live (server-sent events, `GET /api/events`), and after "Enable
  notifications" it raises a browser notification for every new request with Approve/Deny buttons
  (via a service worker; buttons need Firefox 152+ or Chrome - otherwise clicking the notification
  opens the request). Keep a tab open; on macOS the browser itself must be allowed to send
  notifications (System Settings > Notifications).

The admin API is **token-gated**: the loopback bind alone is not a boundary, because the sbx proxy
can re-originate a sandbox's traffic to the host's loopback (see `docs/threat-model.adoc`, F3). The
daemon generates a token at startup, stores it in `~/.local/state/goversbx/admin-token`
(`GOVERSBX_ADMIN_TOKEN` overrides it), and requires it on every admin API/SSE call via
`Authorization: Bearer …` or `?token=…`. Static files and `/api/health` stay public. `goversbx
dashboard` reads the token and opens an authenticated URL, so you normally never see it; opening
`127.0.0.1:8788` by hand shows a "not authenticated" notice.

Sandbox registrations (which sandboxes already have their gateway entry, and the tokens behind
them) are kept in `~/.local/state/goversbx/sandbox-registrations.json` (`GOVERSBX_STATE_DIR`
moves the whole state dir), so a daemon restart - upgrade, `goversbx stop && start`, reboot - does
not cost every sandbox a "please retry" round trip; a registered sandbox's first call after the
restart just works. The file holds secrets and is owner-only; delete it and the daemon falls back to
registering each sandbox again on its next call.

By default `GOVERSBX_SBX_DRY_RUN=true`, so approvals and sandbox-identity registration log what
they *would* run without calling `sbx`. Set it to `false` (and `GOVERSBX_SBX_BINARY` if `sbx` isn't
on `PATH`) to apply real changes.

### Configuration file

On first start the daemon writes a commented config file to `~/.config/goversbx/config.properties`
(`$XDG_CONFIG_HOME` is honored); edit it and restart the daemon to apply. Environment variables
(`GOVERSBX_*`) override the file.

- `autoOpenDashboard` (default `true`) — when a request arrives and **no dashboard is currently
  connected**, the daemon opens the dashboard in your default browser (authenticated). It never opens
  a second window or steals focus while a dashboard is already open: the daemon knows a dashboard is
  open because it holds a live SSE connection. Set it to `false` to rely only on a tab you keep open
  and its notifications. Env override: `GOVERSBX_AUTO_OPEN_DASHBOARD`.
- `autoOpenCooldownMillis` (default `10000`) — how long after an auto-open before it may open again,
  to absorb a burst of requests while the new tab is still connecting.

### Sandbox identity

The daemon has to know which sandbox a tool call comes from, and the sandbox must not be able to
choose the answer. Since 0.8.0 that is decided on the host, in sbx's MCP gateway:

- For each sandbox the daemon mints a random token and registers an entry of its own with sbx:
  `sbx mcp add goversbx-<sandbox> --url http://127.0.0.1:8787/mcp --skip-ssrf-check --header
  'X-Goversbx-Sandbox-Name: ${token}'`, then `sbx secret set mcp:goversbx-<sandbox>:token` (the
  token on stdin, never in the process arguments), then `sbx mcp load goversbx-<sandbox> --sandbox
  <sandbox>`.
- The agent calls the tools through the sandbox's `mcp-gateway` server. The gateway runs on the
  host, calls the daemon from there and adds the header; the daemon maps the token back to the
  sandbox. The sandbox never sees its token, and nothing it sends takes part in its identity.
- A sandbox gets registered by `goversbx run` right after it is created, or by the agent: the shared
  entry `goversbx` from `~/.sbxenv.yaml` (the anchor) offers one tool, `goversbx_setup`, which makes
  the daemon list the running sandboxes (`sbx ls`) and register every static one it doesn't know yet;
  the other tools appear in the agent's tool list a moment later. A call whose token the daemon
  does not know (for example after its state was lost) triggers the same pass and asks the agent to
  retry.
- When a sandbox is gone from `sbx ls`, the daemon removes its entry and the entry's secret from sbx
  (at startup, then every `GOVERSBX_IDENTITY_CLEANUP_SECONDS`, default 60). A sandbox created again
  under the same name gets a new registration and token.

`sbx mcp ls` therefore shows one `goversbx` row and one `goversbx-<sandbox>` row per sandbox.

**Static MCP mode only.** The entries are host-global, and in sbx's dynamic MCP mode an agent can
attach any MCP server registered on the host (`mcp-add`) - another sandbox's `goversbx-<sandbox>`
too - and act in its name. A static sandbox has no such tools. So the daemon reads the mode with
`sbx inspect` before it registers a sandbox and again on every call, and refuses a dynamic one with
the reason and the fix. sbx fixes the mode when a sandbox is created: `sbx env` sandboxes are static
once `goversbx setup` has put the anchor into `~/.sbxenv.yaml`; a dynamic sandbox has to be removed
and created again. In a static sandbox the agent cannot add MCP servers by itself; you add them from
the host with `sbx mcp load`.

**What remains.** A dynamic sandbox elsewhere on the machine - one goversbx never touched, for
example from a plain `sbx run` - can still attach `goversbx-<victim>`. It gains no access for
itself (approvals and credentials are applied to the victim sandbox), but it could ask in the
victim's name. On every tool call that acts for a sandbox the daemon therefore inspects the other
running sandboxes; while one of them holds the caller's entry, the call is refused and nothing is
requested, approved or granted. See `docs/threat-model.adoc`, F5.

**What you see.** The dashboard has a section "Sandboxes that need your attention" for every sandbox
goversbx refuses to serve: one in dynamic mode, one whose registration failed, or one whose entry is
held by another sandbox - with the holder's name and the command that fixes it (`sbx mcp unload
goversbx-<sandbox> --sandbox <holder>`, or `sbx rm <sandbox>` to recreate a dynamic one). The agent
is told that the call was refused and to send you to the dashboard; it is not told the names of
other sandboxes.

To register a sandbox by hand (what `goversbx run` does after `sbx env create`):

```bash
curl -X POST -H "Authorization: Bearer $(cat ~/.local/state/goversbx/admin-token)" \
  http://127.0.0.1:8788/api/sandboxes/<sandbox-name>/register
```

`GOVERSBX_IDENTITY_SANDBOX_PATTERN` (regex, default `.*`) limits which running sandboxes get
registered automatically (the e2e test uses it to leave the host's other sandboxes alone);
`GOVERSBX_SBX_LS_FORMAT_ARGS` (default `--format json`) customizes the `sbx ls` invocation, since
that flag's spelling changed across `sbx` versions (`--json` before v0.48.0).

The network tools are `request_network_access(host, reason, timeoutSeconds?)` and
`check_network_access_status(requestId)`; the credential tools are described under "Credential
requests (GitLab)". For manual testing without sbx, an MCP client on the host can connect to
`http://127.0.0.1:8787/mcp` directly, but a call is only served with a registered token as
`X-Goversbx-Sandbox-Name`: in dry-run, register a name by hand (above) and the daemon log prints
the token it would have set (`<stdin:...>`).

## The sbx kit

`sandbox-kit/kits/goversbx/` is one sbx **v3 mixin kit** for every agent. It needs **sbx 0.55.0 or
newer**. The kit carries no MCP endpoint and no network rule: the tools arrive through the sandbox's
MCP gateway, where the daemon loads the sandbox's registration (see "Sandbox identity"). What it
brings into the sandbox:

| Part | How |
|------|-----|
| The `goversbx-network-access` skill | `agent-skill@1`: linked into the agent's skills directory by sbx (`~/.claude/skills/`, ...) |
| Agent setup | install + startup hook `/usr/share/goversbx/register-mcp.sh`, for every agent it finds: removes the `goversbx-network` entry earlier versions wrote into the agent's config, links the skill where sbx does not, and sets the git credential helper for GitLab |
| The gateway for pi, oh-my-pi and `agy` | the same hook adds an `mcp-gateway` entry pointing at `$MCP_GATEWAY_URL` to `~/.pi/agent/mcp.json`, `<agentDir>/mcp.json` and `~/.gemini/config/mcp_config.json`, unless the agent has one; for agy it also allows the goversbx tools by name in `~/.gemini/antigravity-cli/settings.json`. sbx wires the gateway into the agents it supports itself (Claude Code, opencode, ...) |
| "Use goversbx for blocked hosts" | agent context, plus an always-loaded rule in `~/.claude/CLAUDE.md` for Claude |

One kit arg, `gitlabUrl` (default `https://gitlab.com`, see "Credential requests"). The args
`daemonHost` and `daemonPort` are gone (0.8.0); `goversbx setup` takes them out of the kit entry in
`~/.sbxenv.yaml`. The kit composes with other v3 mixins (repeat `--kit`, or list them under `kits:`
in an `sbxenv.yaml`).

The tools arrive without a server prefix of goversbx's own; the agent shows them under its gateway
entry (Claude Code: `mcp__mcp-gateway__request_network_access`). An agent that sees `goversbx_setup`
but not `request_network_access` calls `goversbx_setup` once.

sbx has no pi/omp agent: layer the kit onto a sandbox where the agent is installed (e.g. `shell`, or
an omp workload kit). An agent installed *after* the sandbox was created is picked up on the next
start, or right away with `sbx exec <name> sh /usr/share/goversbx/register-mcp.sh`.

**Existing sandbox:** `goversbx upgrade <name>` (see "Quick start") adds the kit with `sbx kit add`
without losing the sandbox's files and registers the sandbox. It works only for a sandbox in static
MCP mode; a dynamic one has to be recreated.

The skill's source of truth is `sandbox-kit/skill/`; the kit carries a copy because a kit must be
self-contained. After editing the skill run `./gradlew :sandbox-kit:syncKitSkills` (`check` fails
on drift). `./gradlew :sandbox-kit:packageKits` writes `goversbx.zip` to
`sandbox-kit/build/distributions/`.

### Using plain `sbx` without the `goversbx` launcher

The `goversbx` CLI is convenience around sbx, but two things have to be in place for a sandbox to
be served: the daemon must be running, and the sandbox must be in static MCP mode - which sbx
decides when the sandbox is created.

**With `sbx env`** - run `goversbx setup` once. It puts the kit and the anchor entry into
`~/.sbxenv.yaml`, and from then on a plain `sbx env run` in any project creates a static sandbox
with the kit and the `goversbx` entry attached. Nothing registers the sandbox beforehand in this
case: the agent calls `goversbx_setup` once and the tools appear.

**With `sbx create`** - the kit alone is not enough: a sandbox from `sbx create --kit <kit-dir> ...`
is in dynamic mode and is refused. Create it static, with the anchor attached:

```bash
# once, with the daemon running (sbx connects to the URL while registering it):
sbx mcp add goversbx --url http://127.0.0.1:8787/mcp/setup
# new sandbox:
sbx create --static-mcp goversbx --kit <kit-dir> --name my-sb claude ~/project
```

The `sbx mcp add` line is only needed while `sbx mcp ls` shows no `goversbx` entry. Leave
`--skip-ssrf-check` out here (sbx only warns about the loopback address): `sbx env create` declares
the same entry without it and refuses one "registered with another definition". This is how the
e2e suite creates its sandboxes.

`<kit-dir>` is:

- **repo checkout:** `sandbox-kit/kits/goversbx`.
- **Homebrew / tarball install:** `share/goversbx/kits/goversbx` under the install prefix (what the
  launcher resolves from `GOVERSBX_KITS_DIR`, i.e. `../share/goversbx/kits` next to the `goversbx`
  binary; for Homebrew, `"$(brew --prefix)"/share/goversbx/kits/goversbx`).

What the launcher otherwise handles for you:

- **The daemon must be running** — a kit can't start it (kit hooks run inside the sandbox; the daemon
  needs the host's `sbx` CLI and stays outside the sandbox). Start it once with `goversbx start` (or
  `brew services start goversbx`).
- **Non-default port** — the anchor's URL carries the daemon's port. `goversbx setup` writes it from
  `GOVERSBX_SANDBOX_API_PORT`; with `sbx mcp add` by hand, use the same port.
- **An existing sandbox** — its MCP mode cannot be changed. A static one: `goversbx upgrade <name>`
  (kit and registration). A dynamic one: `sbx rm <name>` and create it again.

## Credential requests (GitLab)

When an agent needs GitLab access (a `401`/`403` from the API, a private repo to clone), it does not
ask you to paste a token. It looks up the narrowest fine-grained permissions with
`list_credential_permissions` and calls `request_credential` for one project or group with a reason.
The dashboard shows the request in its credentials section - sandbox, the verified project or
group, the permissions, the requested expiry - and you can untick permissions and shorten the
expiry before approving.

On approval goversbx mints a fine-grained personal access token on GitLab and hands it to sbx as a
secret behind the placeholder `goversbx-gitlab-token-placeholder-v1`. The agent only ever sees the
placeholder; sbx's proxy swaps in the real token on the way out:

- API: `PRIVATE-TOKEN: <placeholder>` or `Authorization: Bearer <placeholder>`, at the API URL the
  tool answers name.
- git over HTTPS: plain `https://gitlab.com/group/project.git` URLs just work - the kit sets a git
  credential helper in the sandbox that answers username `oauth2` and the placeholder (only if git is
  installed and no helper for that URL exists yet; the user's own git config is left alone).
  For another instance set the kit arg `gitlabUrl` (`--kit-arg goversbx.gitlabUrl=https://gitlab.example.com`,
  or `gitlabUrl:` under the kit's `args:` in `~/.sbxenv.yaml`; `goversbx upgrade --exec` takes
  `GOVERSBX_GITLAB_URL`).

Each sandbox has one token. A further approval mints a new token for everything the sandbox holds,
swaps it in under the same placeholder and revokes the old one. Tokens expire (default 8 h, at most
7 days) and are revoked when they do; `list_credentials` shows what a sandbox holds.

Setup: goversbx uses your `glab` login (`glab auth login`) - the instance `glab` uses by default
(`GOVERSBX_GLAB` names the binary, `GOVERSBX_GITLAB_URL` overrides the instance). Without `glab`,
the dashboard offers a one-time GitLab setup: the instance URL and a command that prints a token
(for example `op read op://...`), kept in `~/.config/goversbx/gitlab.properties`. Credential
requests need real mode (`GOVERSBX_SBX_DRY_RUN=false`); grants are kept in
`~/.local/state/goversbx/credentials.json` (no token values).

Limits: GitLab only, one instance (gitlab.com by default). Tokens act **as you** - pushes and API
calls show up under your name, bounded by the token's permissions and your own access, and the
daemon holds your GitLab token (see `docs/threat-model.adoc`).

## Status

**Current state, the Claude Code MVP test runbook, and open questions: [`docs/status.md`](docs/status.md).**
End-to-end test against a real sbx: `./gradlew :daemon:e2eTest` (see "End-to-end suite" above).

0.8.0 moves sandbox identity to the sbx MCP gateway (sbx 0.55.0 or newer, static-MCP sandboxes
only); what is verified for it, and what still needs a run on a macOS host, is in `docs/status.md`.
Automated: unit tests plus `javalin-testtools` integration tests for the admin API, the registration
endpoint and the MCP endpoints, the contract suite and the launcher tests (`./gradlew check`).
