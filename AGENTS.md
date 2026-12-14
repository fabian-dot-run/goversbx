# AGENTS.md

Guidance for AI coding agents working in this repository. **Start with `docs/status.md`** - the
current implementation state, what is and isn't verified, the next step, and open questions.
**What goversbx is for, and how to decide what goes in: `docs/vision.md`** (proactive permission
gate for cheap project switching, follow sbx where no feature changes fundamentally, easy entry).
**Features are spec-driven**: a feature starts as a spec under `docs/specs/` (convention in
`docs/specs/README.md`), is accepted by the user, and is implemented against the spec's
Given/When/Then scenarios, each of which names the test level that pins it. See
`README.md` for what the project does and `docs/plan.md` for the full design rationale and history
(including the 2026-10-14 revisions that merged the MCP server into the daemon). Sandbox identity
goes through the sbx MCP gateway since 0.8.0: `docs/specs/0006-mcp-via-sbx-gateway/`.

## Releasing

`CHANGELOG.md` is the release notes: every user-visible change gets a line in the upcoming version's
section as part of the change itself, not at release time. `scripts/release-notes.sh <version>`
prints a version's section; the release workflow publishes it as the GitHub release body and the
Homebrew formula's caveats link to it. Bump the version in `build.gradle.kts` and
`McpContext`'s server info together (the v3 kit carries no version), then push the `v<version>` tag.

## Build & run

```bash
./gradlew build                      # build everything, run the full test suite
./gradlew :daemon:test               # unit + fast integration tests only
./gradlew :daemon:shadowJar          # build the daemon fat jar
./gradlew :sandbox-kit:packageKits   # zip each sbx kit (also: syncKitSkills after editing the skill)
./gradlew :daemon:binaryTestJar      # contract suite (src/binaryTest) against the jar - part of check
./gradlew :daemon:binaryTestNative   # trace -> native binary -> contract suite (C toolchain; GraalVM found or downloaded)
./gradlew :daemon:e2eTest            # e2e suite (src/e2eTest) against a REAL signed-in sbx: real daemon, real sandboxes, real policy changes
scripts/package-release.sh           # everything above + release tarball for this platform
scripts/testing/record-client-fixtures.sh   # re-record real Claude Code/pi/opencode MCP traffic
scripts/goversbx run                 # on the HOST, in a project dir: daemon, user defaults, sbxenv.yaml, sbx env create/run
scripts/e2e-claude.sh                # on the HOST: the 0.7.0 path (direct call to the daemon), not rerun since 0.8.0
scripts/diagnose-gitlab-credentials.sh  # on the HOST: epic 0004 spike (fine-grained PAT, git auth forms, set-custom)
scripts/diagnose-glab-token.sh       # on the HOST: epic 0004 slice 1 measurements M1-M5 (glab token, refresh, group scope)
```

`./gradlew :daemon:e2eTest` is the e2e suite proper (`GOVERSBX_E2E_*` knobs in `E2eConfig`; runs on the host
or inside the nested dev sandbox, see `docs/status.md`). The bash scripts
`scripts/e2e-{claude,pi,omp,opencode}.sh` were only adapted mechanically for 0.8.0 (no `daemonPort`
kit arg, sandboxes created with `--static-mcp none`, no `goversbx-network` entry expected); their
agent-side steps still call the daemon directly from inside the sandbox and fail against a 0.8.0
daemon until they are rewritten to go through the gateway (each header says so).
`scripts/e2e-claude.sh` takes `SBX=<binary>`; the stub `scripts/testing/fake-sbx` (usage in its
header) stands in for sbx, also for `scripts/goversbx` (`SBX=... GOVERSBX_STATE_DIR=<tmp>`). Keep the host scripts bash
3.2 compatible - the host is macOS (no `timeout`, no bash 4 features).

### JDK/Gradle quirks (don't "fix" these without reason)

- The root `build.gradle.kts` does **not** use a Gradle Java toolchain. Instead every
  `JavaCompile` task gets `options.release.set(21)`. This was deliberate: only a single (newer)
  JDK is guaranteed to be on `PATH` in the environments this builds in, and toolchain
  auto-provisioning needs network access to a JDK distribution service that may not be allowed.
  `--release 21` compiles Java-21-compatible bytecode with whatever JDK is actually present.
- `gradle/wrapper/gradle-wrapper.properties` has `validateDistributionUrl=false`. Gradle's own
  wrapper-generation preflight does a HEAD request against the distribution URL, and GitHub's
  release-asset redirect chain (services.gradle.org → github.com → objects.githubusercontent.com)
  401s/403s on HEAD even though GET works fine. Don't re-enable this unless you've confirmed HEAD
  works through whatever network path you're building on.
- The Gradle version is pinned to a specific 9.x release in the wrapper properties because older
  Gradle (8.11 and earlier tested) fails to even configure a Kotlin DSL build script on newer JDKs
  — its embedded Kotlin compiler can't parse a JDK version string like `25.0.4.1`. If you bump the
  JDK running Gradle, check this still works before assuming it's fine.
- `junit-jupiter` alone is not enough for Gradle 9's test task to find JUnit 5 tests - it also
  needs `org.junit.platform:junit-platform-launcher` on `testRuntimeOnly`
  (`daemon/build.gradle.kts`). Without it, `./gradlew :daemon:test` fails with "Could not load
  JUnit Platform" rather than just finding zero tests, which is a confusing failure mode if you
  ever strip this dependency while "cleaning up" the build file.

### Native image (macOS release via Homebrew)

- Releases ship a GraalVM native binary, not the jar. native-image only sees reflection and
  classpath resources it's told about. Sources of that metadata:
  - **generated on every native build**: `nativeCompile` depends on `nativeMetadata`, which runs
    the contract suite (`src/binaryTest`) against the jar under GraalVM's tracing agent into
    `build/native-metadata/` and feeds that to native-image (`configurationFileDirectories`).
    Nothing generated is committed, so it can't go stale. Don't reintroduce committed agent output.
  - `McpSchemaReflectionFeature` (`--features`): registers every `McpSchema` type, because which
    ones a session deserializes depends on the client (v0.2.0 broke on Claude Code's capabilities).
  - `src/main/resources/META-INF/native-image/run.fabian/goversbx-daemon-static/`: the hand-written
    `public/**` glob.
  - GraalVM's reachability-metadata repository for libraries (`metadataRepository`).
- **The suite is the metadata.** A code path no test exercises has no metadata, and that fails
  only at runtime in the binary - the jar and `./gradlew check` stay green. So any new route, JSON
  type, sbx interaction or error path needs a test in `src/binaryTest`, and `binaryTestNative` must
  pass before a release (`scripts/package-release.sh` and the release workflow run it).
- `src/binaryTest` is black-box on purpose: it must not depend on daemon classes (no
  `main` output on its classpath), only HTTP/MCP plus test fakes: `FakeSbx`, `FakeGitLab` (an HTTP
  server in the test JVM) and `FakeGlab` (a `sh` script). `FakeSbx` is a `sh` script that records
  every argv in `calls.log` (with ` <stdin:VALUE>` appended for `secret set` and `--value-stdin`
  calls) and answers per first argument - `ls`, `secret`, `policy`, `inspect`, `mcp` - from files a
  test sets with `respond(command, exit, output)`. By default every sandbox inspects as static with
  only the anchor attached; `inspect(name, mode, servers...)` answers for one sandbox, and
  `tokenFor(name)` returns the token the daemon passed to `secret set mcp:goversbx-<name>:token`.
  A test acts as the gateway by sending that token as the identity header. `DaemonProcess` points `GOVERSBX_GLAB` at
  a non-existent path unless a test passes a fake glab. The approval test that opens network access
  to the GitLab host (S14) runs only on the JVM daemon: it maps `gitlab.binary-test` to `127.0.0.1`
  via `-Djdk.net.hosts.file` (`allowHost` rejects IP literals and `localhost`), handed over through
  `JAVA_TOOL_OPTIONS`, which only a JVM reads - so `binaryTestNative` skips it. Error paths count: v0.2.0's
  binary also answered every MCP error with a 500, because Jackson serializing an exception needs
  `Throwable` reflection - found by the suite, not by hand.
- native-image can't cross-compile: the macOS arm64 binary is built on an Apple Silicon runner
  (`.github/workflows/release.yml`). GraalVM itself: `GRAALVM_HOME` wins (the workflow sets it);
  without it the build asks for a Gradle toolchain (GraalVM 25, native-image capable) - one found
  on the machine or downloaded into `~/.gradle/jdks` by the foojay resolver plugin in
  `settings.gradle.kts`. A Linux build in a sandbox is still a valid check of the
  metadata. `--no-fallback` is gone on purpose (deprecated no-op in GraalVM 25).

## Bounded contexts and hexagonal layering (`daemon` module)

The daemon is the **only** deployable now (there used to be a separate `mcp-server` process and a
shared `common` module - both were folded in here; see `docs/plan.md`'s 2026-10-14 revision for
why). Internally it is split into bounded contexts under `daemon/src/main/java/run/fabian/daemon/`:

- **`networkaccess`** - the approval workflow. Layered `domain` → `application` (+ `port`) →
  `adapter`, with a published `api` package (`NetworkAccessApi`, `NetworkAccessRequestView`,
  `RequestStatus`).
- **`mcp`** - pure MCP-protocol translation. Has no domain of its own by design - it only adapts
  MCP tool calls into calls on `networkaccess.api`.
- **`sandboxidentity`** - gives each sandbox its own registration in the sbx MCP gateway and
  resolves the token a call carries back to its sandbox (see "Sandbox identity" below). No domain -
  it's an `application` service (+ `port`) → `adapter` around `sbx` CLI calls, same shape as
  `networkaccess`'s `sbx` adapter: `SbxMcpGatewayPort` (`SbxCliMcpGatewayAdapter`: `mcp add` +
  `secret set` + `mcp load`, `inspect`, `mcp rm` + `secret rm`), `SbxSandboxListPort`
  (`SbxCliSandboxListAdapter`: `sbx ls`) and a `SandboxRegistrationStore` port whose
  `adapter.persistence.FileSandboxRegistrationStore` keeps registrations across daemon restarts
  (`~/.local/state/goversbx/sandbox-registrations.json`). Publishes
  `sandboxidentity.api.SandboxIdentityApi` (`resolveSandbox`, `refusalFor`,
  `registerAnyUnregisteredSandboxes`; records `SandboxRef`, `SetupReport`, `SandboxProblem`),
  because `mcp` calls into this context on every tool call - same cross-context rule as
  `networkaccess.api`.

- **`userdefaults`** - not a daemon concern at all: the file work behind `goversbx setup/init/run`
  (spec 0003 slice 3), run as `goversbx-daemon config ...` and exiting before any listener starts
  (`Main` dispatches on `args[0]`). It lives in the binary because the launcher is bash and the
  work needs a YAML parser. `UserDefaultsEditor` is pure text in/out: it owns one `kits` entry of
  `~/.sbxenv.yaml` (path ending in `/kits/goversbx`; the kit args `daemonPort`/`daemonHost` are
  taken out of it, other args stay), one `mcp.servers` entry named `goversbx` (the anchor,
  `url: http://127.0.0.1:<port>/mcp/setup`, `--port` = the daemon's sandbox-facing port) and the
  `agent` when there is none.
  **It never re-serializes the user's file**: snakeyaml-engine is used only to find positions
  (`Compose`, node marks - code points, converted to char offsets), every change is a splice into
  the original text, a layout it cannot splice (flow-style entry that needs an arg, `kits` not a
  list, invalid YAML) is refused with `UnusableFileException`, and every result is planned again
  and must come out clean before it is written. Don't replace this with a load/dump round trip -
  it would reformat comments and quoting the user wrote. `ConfigCommand` does argv, files (backup,
  temp + rename, symlink target, mode) and exit codes (0 ok / 1 unusable / 2 drift on `--check` /
  3 agent needed - nothing is written with 3). The home directory is `$HOME` first, like sbx's Go
  `os.UserHomeDir`, so both mean the same file (and tests can redirect it).

- **`credentialaccess`** - credential requests (spec 0004, slice 1: GitLab). Same layering as
  `networkaccess`: `domain` (`Permission`, `PermissionCatalog`, `Scope`, `SandboxCredential`, ...)
  → `application` (`CredentialAccessService`, ports `CredentialProvider`, `SandboxSecretPort`,
  `CredentialStore`, `HostAccessPort`) → `adapter`, published `api.CredentialAccessApi` for the
  `mcp` tools (`list_credential_permissions`, `request_credential`, `check_credential_status`,
  `list_credentials`). The GitLab provider talks HTTP to the instance with **the user's own token**,
  read per call from `glab` (`GOVERSBX_GLAB`, default `glab`; instance = glab's host from its
  **global** config, `config get host -g`, or `GOVERSBX_GITLAB_URL`) or from the command configured
  once in the dashboard (`~/.config/goversbx/gitlab.properties`, wins over glab; https only). glab,
  the token command and `sbx` run in the state dir (`DaemonConfig.workingDirectory()`, and the
  launcher starts the daemon there): never in a project a sandbox can write to. **One token per
  sandbox**: every approval is a rotation - mint(union) → save (new id as a pending revoke) → attach
  (`sbx secret set-custom --value-stdin`, always the placeholder literal
  `goversbx-gitlab-token-placeholder-v1`) → save (credential, previous id pending) → revoke the
  previous token → save; keep that order: **every token id is in `credentials.json` before it can be
  anywhere else**, and pending revokes are retried every tick and after a restart (a failed first
  save aborts before the attach). `CredentialStore.save` throws - don't swallow it in the adapter.
  A credential belongs to a sandbox **incarnation** (`sandboxId`, the `sbx ls` id): one of another id
  under the same name is from a removed sandbox and is retired, never merged or "already held".
  Never put a token value in a log line, argv, a file or an answer (`MintedToken.toString`
  hides it). Requests are refused in dry-run (`GOVERSBX_SBX_DRY_RUN=true`). Grants persist in
  `$GOVERSBX_STATE_DIR/credentials.json` (scopes, token ids, expiry, pending revokes - no values).

**The rule**: a bounded context must never import another one's `domain`, `.application`, or
`.adapter` directly - only its published `.api` package. This is enforced by convention/code
review, not by the Java module system (JPMS would be real overkill here given Jetty/Reactor aren't
cleanly modularized). If you add a fourth concern to this daemon, give it the same shape.

`networkaccess`'s aggregate is one request for exactly one host (`NetworkAccessRequest.getHost()`),
always pending until a human decides it - the service keeps no memory of earlier grants, so a
request for a host approved before is asked again. The F3 admin-port guard is
`domain.LocalTargetGuard`, applied by the service in `hostRejectionReason`/`createRequest` (the
admin port is a constructor argument); the MCP tool has no guard of its own.

Within `networkaccess`: `domain` has zero framework dependencies (no Javalin, no Jetty, no MCP
SDK, no `ProcessBuilder`) and owns its own invariants - e.g. `NetworkAccessRequest.approve()`/
`.deny()` throw `AlreadyDecidedException` themselves rather than callers re-checking status first.
Host input validation lives here too: `HostValidation` is the single rule for what a requestable host
is (threat-model F2 - a plain hostname, no wildcards/URLs/IP literals), enforced as an invariant in
`createRequest` (`InvalidHostException`) and exposed to the `mcp` tool via
`NetworkAccessApi.hostRejectionReason` so that context never imports the domain directly.
`application` (`NetworkAccessService`) orchestrates the domain through driven ports
(`RequestRepository`, `SbxPolicyPort`) it doesn't know the implementation of. `adapter` implements
those ports (`adapter.persistence`, `adapter.sbx`) and hosts the driving HTTP adapter
(`adapter.web.AdminApiController`).

- **Two separate Javalin instances in one process, on purpose** (`Main.java`): one hosts only the
  two mounted MCP servlets (`/mcp/*` and the anchor's `/mcp/setup/*`) + `/api/health` on the
  "sandbox-facing" port (`GOVERSBX_SANDBOX_API_PORT`, default 8787; bound to `127.0.0.1` unless
  `GOVERSBX_SANDBOX_API_BIND` says otherwise - only the sbx MCP gateway on the host calls it, no
  sandbox does); the other hosts the admin REST API + static web UI, bound to `127.0.0.1` only
  (`GOVERSBX_ADMIN_PORT`, default 8788). This is a security boundary, not an accident: there's no
  authn in this MVP, and a sandbox must never be able to reach the approve/deny endpoints. If you
  add a new endpoint, think about which of the two it belongs on before adding it, and don't merge
  them into one listener to "simplify" it. The `127.0.0.1` bind is necessary but **not** sufficient on
  its own: the proxy re-originates sandbox traffic as host loopback, so a sandbox CAN reach the admin
  port once any loopback host is allowed (threat-model F3, confirmed via
  `scripts/diagnose-admin-reachability.sh`). So the admin API is **token-gated**
  (`admin.AdminTokenFilter`, wired first in `Main`): every `/api/*` call except `/api/health` needs
  the token (`Authorization: Bearer` or `?token=`); static files and health stay public. The token
  lives in `admin.DaemonConfig` (file `~/.local/state/goversbx/admin-token`, or `GOVERSBX_ADMIN_TOKEN`;
  the same state dir holds `sandbox-registrations.json`, see "Sandbox identity"),
  reaches the browser via `goversbx dashboard`, and a sandbox never has it. A new admin endpoint must
  stay under `/api/*` so it's covered; don't add public admin endpoints. `RequestNetworkAccessTool`
  additionally refuses a request that targets the daemon's own admin port or a `*` wildcard
  (`McpContext.build` is passed `selfAdminPort`) - keep that too.
- The `admin` package holds daemon-wide infrastructure wired by `Main` (not a bounded context):
  `DaemonConfig` (admin token + the user-editable `~/.config/goversbx/config.properties`, env overrides
  via `GOVERSBX_*`), `AdminTokenFilter`, `BrowserOpener`, `AdminEventStream` (the one SSE stream
  `/api/events` for every context: `created`/`decided` for network requests,
  `credential-created`/`credential-decided`/`credential-changed` for credentials) and
  `DashboardAutoOpener`. The auto-opener opens the dashboard on a network or credential request only
  when no dashboard is connected - "connected" = the admin event stream has a live SSE client
  (`AdminEventStream.hasConnectedClients`), which is how it avoids reopening or stealing focus from
  an open tab. Default on; `autoOpenDashboard=false` disables it.
- `SbxCliPolicyAdapter` and `SbxCliMcpGatewayAdapter` both default to `GOVERSBX_SBX_DRY_RUN=true`
  (log the command they'd run instead of executing it; in dry-run `inspect` answers "static, nothing
  attached", and the logged `secret set` line is the only place the minted token shows). Don't flip
  this default - real sandboxes get their network policy changed and registrations written to sbx by
  these calls.

### Sandbox identity

Identity travels as an HTTP header (`X-Goversbx-Sandbox-Name`, see `McpContext`'s
`contextExtractor`), read by the mcp tool handlers via
`exchange.transportContext().get(McpContext.SANDBOX_NAME_CONTEXT_KEY)` - there is no more
per-process `$SANDBOX_NAME` env var now that one daemon process serves every sandbox.

The header is **added on the host by the sbx MCP gateway, not by the sandbox** (spec 0006, sbx >=
0.55.0). Per sandbox `N` the daemon makes one gateway registration (`SbxCliMcpGatewayAdapter.attach`),
in this order - the secret must be stored before the load:

```
sbx mcp add goversbx-N --url http://127.0.0.1:<sandboxApiPort>/mcp --skip-ssrf-check \
    --header 'X-Goversbx-Sandbox-Name: ${token}' --no-input
sbx secret set mcp:goversbx-N:token --force --no-input      # value on stdin, never in argv
sbx mcp load goversbx-N --sandbox N --no-input
```

The agent calls the tools through its `mcp-gateway` server; the gateway calls the daemon from the
host with that registration's header. Identity is "which registration is attached to which
sandbox", and nothing a sandbox sends takes part in it.

**The header value is a per-sandbox secret token, NOT the sandbox name** (F1 in
`docs/threat-model.adoc`). The daemon mints a random `gvsbx-<base64url>` token per sandbox and
keeps a private token &rarr; incarnation map; `SandboxIdentityApi.resolveSandbox(headerValue)` maps
an incoming token back to its `SandboxRef(name, id)` (the `sbx ls` id; null when unknown). Never
treat the header value as a name: names are public. One token per sandbox name - a re-registration
drops the older one.

- **Static MCP mode only.** Registrations are host-global, and in sbx's dynamic mode an agent has
  `mcp-add` and can attach any of them, `goversbx-<other>` included (epic 0006 E3). So `register`
  reads `sbx inspect N --format json` first (`mcp_mode`, `mcp_servers`): not `static` (or inspect
  failing) means nothing is written to sbx and the answer names the reason and the fix (`sbx rm N`,
  then `goversbx run`). sbx fixes the mode at creation; nothing converts a sandbox. Don't add a path
  that serves a dynamic sandbox.
- **`refusalFor(sandbox)` runs on every tool call that acts for a sandbox**
  (`CredentialToolSupport.refusal`, after `resolveSandbox`; `check_network_access_status` takes
  only a request id and no identity): it inspects the sandbox itself (dynamic by now -> refused)
  and, via `sbx ls`, every other running sandbox; if one of them has `goversbx-N` in its
  `mcp_servers` (a dynamic sandbox elsewhere on the machine attached it), the call is refused and
  nothing is created. The answer to the agent names no other sandbox. A sandbox sbx cannot inspect
  right now is passed over. Cost: one `sbx ls` plus one `sbx inspect` per running sandbox per call -
  tool calls are human-paced; don't cache it away. A new tool that acts for a sandbox must call
  both `resolveSandbox` and `refusal`.
- **Problems for the human** (`SandboxProblem`, kinds `not-served` and `foreign-attachment`, each
  with the fixing command) are kept per sandbox name in memory, replaced or cleared whenever that
  sandbox is looked at again, and served by `GET /api/sandboxes/problems` for the dashboard section
  "Sandboxes that need your attention".
- **The anchor**: `McpContext` builds a second MCP server at `/mcp/setup` (`SETUP_ENDPOINT`) with
  one tool, `goversbx_setup` (`SetupTool`). It is what the shared registration `goversbx` in
  `~/.sbxenv.yaml` points at: one declared `mcp.servers` entry makes every `sbx env` sandbox static,
  and the entry must stay attached (unloading a static sandbox's declared server can turn it dynamic,
  epic 0006 E9). The endpoint carries no identity and acts for nobody: the tool runs
  `registerAnyUnregisteredSandboxes()` and answers with counts (`SetupReport`), never with the names
  of other sandboxes. Its tool name must not collide with a real tool's - the gateway refuses a
  second server with the same tool name.
- A header value that **doesn't resolve to a token** (`resolveSandbox(...)` returns empty: no header,
  a stale token after the daemon lost its state, a made-up value) makes the tool call
  `registerAnyUnregisteredSandboxes()` (which runs `sbx ls` and registers every running, static
  sandbox this daemon doesn't already know about - not just the one that triggered it) and tell the
  agent to retry, without creating a request.
- **Registrations are durable** (`SandboxRegistrationStore` port, `FileSandboxRegistrationStore`
  adapter): the registered incarnations (`name@id`), the token -> name map and the token -> id map
  (`tokenIds`, additive: older files load with unknown ids) are saved to
  `~/.local/state/goversbx/sandbox-registrations.json` (`GOVERSBX_STATE_DIR`, owner-only, atomic
  rename) after every successful registration and loaded at startup, so a restarted daemon resolves a
  registered sandbox's token on its very first call. Losing registrations on restart is **not
  acceptable** (the user's call): the registration in sbx outlives the daemon. Don't go back to
  in-memory-only. The reactive re-registration remains the fallback for a lost/corrupt file: the
  stale token doesn't resolve, one re-registration mints a fresh token, replaces the header secret
  and loads the registration again - the repeated `sbx mcp load` is what makes the gateway connect
  with the new secret, a changed secret alone is not picked up - and the next retry works
  (contract-tested in `SandboxIdentityTest`). The file is written through Jackson's tree model on
  purpose - no reflection on daemon types, so it needs no extra native-image metadata.
  `DaemonProcess` gives every test daemon its own `GOVERSBX_STATE_DIR`; a restart test passes the
  same one to two daemons.
- **Cleanup** (`removeRegistrationsOfRemovedSandboxes`, at startup and every
  `GOVERSBX_IDENTITY_CLEANUP_SECONDS`, default 60): a registered incarnation that `sbx ls` (any
  state) no longer lists is forgotten, and `sbx mcp rm --force goversbx-N` plus `sbx secret rm -g
  mcp:goversbx-N:token --force` and `...:token:endpoint` run - `sbx mcp rm` alone keeps both secret
  records. Not when a sandbox of that name exists again (it owns `goversbx-N` now), and not when
  `sbx ls` fails: a failed listing must never read as "no sandbox exists"
  (`SbxSandboxListPort.listAllSandboxes` returns empty for it).
- `GOVERSBX_SBX_LS_FORMAT_ARGS` (default `--format json`) exists because `sbx ls`'s JSON flag
  spelling changed across `sbx` versions (`--json` before v0.48.0) - don't hardcode one spelling if
  you touch `SbxCliSandboxListAdapter`.
- `SandboxSummary` (the `sbx ls` JSON row DTO) only declares `name`/`id`/`status` and ignores the rest
  via `@JsonIgnoreProperties(ignoreUnknown = true)` - this is deliberate, not an oversight; don't
  "complete" it with every field sbx happens to return. Same for the two `sbx inspect` fields in
  `SbxCliMcpGatewayAdapter.Inspected`.

The admin-only `POST /api/sandboxes/{name}/register` registers one sandbox by name (`goversbx run`
calls it right after `sbx env create`, `goversbx upgrade` after `sbx kit add`), but it is not the
only path a sandbox gets registered through. It looks the sandbox's id up with `sbx ls` (stopped
sandboxes too, `SbxSandboxListPort.idOf`), so the token names the incarnation; without an id the
token resolves with an unknown one. It is not filtered by the sandbox pattern.

- Every sbx call of the gateway adapter carries `--no-input`; `sbx mcp rm`, `sbx secret rm` and an
  overwriting `sbx secret set` ask for confirmation otherwise and fail without a terminal (hence
  `--force`). `sbx mcp add` connects to the endpoint while registering it, so the daemon must be
  listening. sbx flag names have churned - prefer `sbx <cmd> --help` output or a real invocation
  over doc summaries.
- `registerAnyUnregisteredSandboxes()` looks at every running sandbox matching
  `GOVERSBX_IDENTITY_SANDBOX_PATTERN` (default `.*`, i.e. all of them - including sandboxes that have
  nothing to do with goversbx; the dynamic ones among them show up as problems in the dashboard).
  Narrow it for test runs.
- A sandbox name needs no mapping into a registration name: sbx accepts every valid sandbox name
  behind `goversbx-` (slice 1, M5).

## Launcher (`scripts/goversbx`)

Thin on purpose (spec 0003 D6, `docs/vision.md`): its own verbs are `run`, `init`, `setup`,
`upgrade`, `start`, `stop`, `status`, `logs`, `dashboard`, `version`, `help` and `sbx`;
**every other first argument is `exec sbx "$@"`** - don't add a verb for something sbx can do.
`setup` (`goversbx-daemon config user-defaults --kit-dir ... --port <sandbox port>`) keeps the kit
entry and the anchor (`mcp.servers` entry `goversbx`, the daemon's `/mcp/setup`) in `~/.sbxenv.yaml`;
`require_sbx` (in `setup` and `upgrade`) refuses sbx older than `MIN_SBX` (0.55) with both ways out
(update sbx, or stay on goversbx 0.7.0).
`run` = daemon, `setup --quiet`, scaffold, `sbx env plan` (the sandbox **name is read from its
`Name:` line**, never derived - sbx 0.53 no longer guarantees `<agent>-<dir>`), `sbx env create` +
register for a new sandbox (create -> register -> attach, so the gateway registration is loaded
before the agent starts; a refusal by the daemon is printed, a daemon that cannot be reached is one
warning - the agent's `goversbx_setup` call is the fallback - and `run` attaches either way),
`exec sbx env run`. An existing sandbox in dynamic MCP mode gets `say_dynamic` (why it is not served,
`sbx rm` + `goversbx run`) and is attached all the same. Never pass a path argument to `sbx env`: sbx then
skips `~/.sbxenv.yaml` and the goversbx kit with it. `run` only knows `--agent`, `--name`,
`--force`, `-- ARGS`; resist forwarding more flags (`goversbx env run ...` already does). Only
`sbxenv.yaml` is a project file - sbx does not read a `.sbxenv.yaml` dotfile in a project.
`upgrade` (slice 4) = `sbx ls` -> the sandbox whose workspace is exactly `$PWD` (several: list and
stop) -> `sbx inspect` (a dynamic sandbox is refused here, before anything changes, also with
`--exec`) -> `sbx kit add` in the foreground (sbx's permission prompt needs the user's
terminal; nothing skips it) -> register (a refusal by the daemon is exit 1). **It never interprets
sbx's error text** - sbx refuses `kit add` in several differently worded ways - and never falls back
by itself: `--exec` (`sbx cp` of the kit's payload, `register-mcp.sh` via `sbx exec`; no policy
rule - sandboxes do not call the daemon) is an explicit second step.
sbx's JSON is read by `goversbx-daemon sbx-json` (package `sbxjson`, Jackson tree model, only the
fields needed: `workspace-sandboxes`, `sandbox`, `mcp` for `mcp_mode`/`mcp_servers`, `registration`
for the daemon's answer to `/register`), not by `grep`/`sed`: workspace paths contain spaces. An `sbx env` sandbox does not
pick up a kit that joins the user defaults after its creation, which is why `run` hints at
`upgrade` for an existing sandbox without the kit.
Tests: `scripts/testing/test-launcher.sh` against `fake-sbx` with `HOME` pointed at a temp
directory; it also runs the kit's `register-mcp.sh` in fake homes. `fake-sbx` implements `version`
(`FAKE_SBX_VERSION`), `create|run`, `env plan|create|run|rm`, `ls`, `inspect`, `kit validate|add`,
`cp`, `exec`, `policy`, `secret set-custom|set|rm` and `mcp add|rm|ls|load|unload`, and logs every
call. It models the MCP mode the way sbx fixes it at creation: `create --static-mcp X` and an
`sbx env` sandbox whose merged environment has an `mcp:` block are static, everything else is
dynamic; `inspect` reports `mcp_mode` and `mcp_servers` (the environment's `- name:` entries plus
what `mcp load NAME --sandbox S` added, minus `unload`), `FAKE_SBX_MCP_MODE` overrides the mode.
`mcp add|rm` and `secret set` (value read from stdin) are only acknowledged.

## Testing conventions

- Unit tests (`networkaccess/domain`, `networkaccess/application`): plain JUnit 5, no Javalin/Jetty
  involved. Use the real `InMemoryRequestRepository` as a fast, correct test double rather than
  mocking the repository port.
- Fast integration tests (`networkaccess/adapter/web`, `mcp`, `sandboxidentity/adapter/web`): use `io.javalin.testtools
  .JavalinTest.test(app, (server, client) -> {...})` - boots the real app on an ephemeral port,
  tears down automatically. For the MCP endpoint specifically, drive it with the MCP Java SDK's
  own sync client (`McpClient.sync(HttpClientStreamableHttpTransport.builder(origin + "/mcp")
  .build()).build()`) against `client.getOrigin()` rather than hand-rolling JSON-RPC - see
  `McpEndpointIntegrationTest` for the pattern, including how to exercise "a human approves while
  the tool call is blocked" by calling `NetworkAccessService` directly from a background thread in
  the same JVM.
- E2e suite (`daemon/src/e2eTest`, task `e2eTest`, not in `check`): black-box like `binaryTest`
  (no daemon classes on its classpath), but against a REAL `sbx` (>= 0.55.0) and the real jar in
  real mode. One shared fixture (`E2eEnvironment`, built once, closed once by `E2eSuite` via the
  root store): a restartable daemon on `127.0.0.1` with `GOVERSBX_IDENTITY_SANDBOX_PATTERN` limited
  to the run's prefix, the anchor registered with `sbx mcp add <anchor> --url .../mcp/setup` (under
  a name of the run when the machine already has a `goversbx` entry - that one is the user's), plus
  sandboxes `<prefix>-a` (with workspace) and `<prefix>-b` (without), both created static
  (`sbx create --static-mcp <anchor> --kit ...`) *before* the first registration so a collision
  between them would show; `createDynamicSandbox` makes one without `--static-mcp`. Teardown removes
  the sandboxes, then every `goversbx-<prefix>*` registration with both secret records and the
  anchor it registered. Classes and methods run in `@Order` (`junit-platform.properties`); the agent
  side always runs INSIDE a sandbox via `sbx exec` (`Sandbox.callTool`: curl to the sandbox's own
  gateway, `$MCP_GATEWAY_URL`) - never from the test JVM and never to the daemon directly, which
  would bypass the gateway and the whole point. Real agents (`claude -p`) are
  `@Tag("agent")` and skipped unless `GOVERSBX_E2E_AGENTS` names them. Don't read `SANDBOX_NAME` in
  it: inside a dev sandbox that is the OUTER sandbox's name.
- The `javalin-testtools` artifact version must track the `javalin` version exactly
  (`gradle/libs.versions.toml`) - they're versioned in lockstep by upstream.
- **Javalin 7 specifics** (migrated from 6 in 2026-10): routes are registered on `config.routes`
  (a `JavalinDefaultRoutingApi` with `get`/`post`/`before`/`sse`/`exception`) **inside**
  `Javalin.create(cfg -> { ... })`, not on the `Javalin` instance (`app.get(...)` no longer exists).
  So the controllers/filter take a `JavalinDefaultRoutingApi`, and `Main` registers them in the
  create lambda. Jetty is 12/EE10: `ServletHolder`/`ServletContextHandler` are
  `org.eclipse.jetty.ee10.servlet.*`. `SseClient.sendEvent` is `sendEvent(event, data, id)` (pass
  `null` id). `javalin-testtools` 7 dropped OkHttp - its `Response`/`Request.Builder` wrap
  `java.net.http`, and there's no raw-client accessor (drive SSE in tests with `java.net.http`
  directly). `Context`, `JavalinJackson`, `config.staticFiles.add`, `UnauthorizedResponse` are
  unchanged. JUnit (6.x), Jackson (2.x classic) and slf4j track latest.

## MCP Java SDK notes

Pinned at `2.0.1` (`gradle/libs.versions.toml`, `mcp-sdk`). This SDK is young and its API has
churned across versions; verify against the actual jar with `javap` rather than assuming method
names from memory if you bump it (`mcp-core-<version>.jar` can be pulled straight from Maven
Central).

- **Transport: HTTP (Streamable), not stdio.** `McpContext.build(...)` constructs an
  `HttpServletStreamableServerTransportProvider` (it literally **is** a `jakarta.servlet
  .http.HttpServlet`) and mounts it onto the sandbox-facing Javalin instance's own Jetty server via
  `config.jetty.modifyServletContextHandler(handler -> handler.addServlet(new
  ServletHolder(mcp.servlet()), "/mcp/*"))` - no second web server, no Spring. The anchor is a
  second provider + server of its own (`mcp.setupServlet()`, mounted at `/mcp/setup/*`; the longer
  servlet mapping wins over `/mcp/*`). Streamable HTTP is what `sbx mcp add --url` registers with
  the gateway (see `docs/plan.md`'s 2026-10-14 revision for why this is not a stdio process).
- The artifact `io.modelcontextprotocol.sdk:mcp` is just a thin aggregator POM pulling in
  `mcp-core` (the actual classes) and `mcp-json-jackson3` (the default JSON mapper
  implementation, using `tools.jackson.*` — Jackson 3, **not** the classic `com.fasterxml.jackson`
  used by `networkaccess.adapter.web.JsonSupport`; these are two unrelated Jackson majors living in
  the same classpath on purpose, don't try to unify them).
- There is no SDK-wide "default JSON mapper" static accessor. `McpContext` constructs one
  explicitly via `new JacksonMcpJsonMapperSupplier().get()`.
- A tool handler reads per-request context (like the sandbox-name header) via
  `McpSyncServerExchange.transportContext()`, populated by the `McpTransportContextExtractor`
  passed to the transport provider's builder - this is how request-scoped data gets into a tool
  call now that there's no per-process env var to read.

## Sandbox kit

`sandbox-kit/kits/goversbx/` is ONE real sbx **v3 mixin kit** for every agent (`goversbx.yaml` +
`goversbx.dockerfile` + `stage/`; spec: `docker/sandbox-kit-spec`), needs sbx >= 0.55. Applied at
create time (as an entry under `kits:` in `~/.sbxenv.yaml` for `sbx env`, or
`sbx create --static-mcp <anchor> --kit sandbox-kit/kits/goversbx --name N claude <ws>`), or added
to an existing all-v3 sandbox with `sbx kit add <name> <kit dir>` - sbx may ask to approve the kit
and needs a terminal for that (no flag skips it). sbx builds the source directory on the host with
its kit builder. **The kit carries no MCP endpoint and no network rule**: the tools reach the agent
through the sandbox's own MCP gateway, where the daemon loads the sandbox's registration, and
sandboxes do not call the daemon. That only works for a sandbox in static MCP mode - the kit cannot
make one; a sandbox from a plain `sbx create --kit ...` is dynamic and is refused by the daemon. The
daemon is agent-agnostic, and so is the path: an agent sbx wires its gateway into needs nothing from
the kit but skill and instructions; for one sbx does not wire, add a section to `register-mcp.sh`
that points it at the gateway, without touching `daemon/`.
Design and measurements: `docs/specs/0003-sbx-env-native/epic.md` (Evidence E1-E19) and
`docs/specs/0006-mcp-via-sbx-gateway/`.

- **Stay inside what `sbx kit add` can apply**: a bundled skill, install and startup hooks, agent
  context (network allow rules too, but the kit has none). No `credential@1`, `volume@1`, `port@1`,
  lifecycle `files`, deny rules - any of those makes the kit create-only.
- The payload lives under `/usr/share/goversbx/` (a prefix no other kit names), staged from
  `stage/` by a dockerfile with no base image (`FROM scratch` + `COPY --chmod`), so the build needs
  no pull. A v3 kit has no `files/` channel - content only comes from its dockerfile.
- The kit must be self-contained (its build context is the kit directory), so it carries a **copy**
  of the shared skill. The source of truth is `sandbox-kit/skill/goversbx-network-access/`; after
  editing it run `./gradlew :sandbox-kit:syncKitSkills`. `check` fails (`verifyKitSkills`) if the
  copy has drifted.
- One arg: `gitlabUrl` (default `https://gitlab.com`, exported as `GOVERSBX_GITLAB_URL` via
  `args.<name>.env` - v3 has no `environment:` block) names the instance for the git credential
  helper (epic 0004 slice 2). Don't bring back an arg for the daemon's address: nothing in the
  sandbox needs it, and `UserDefaultsEditor` removes `daemonPort`/`daemonHost` from the user's kit
  entry.
- The skill is declared with `agent-skill@1` (`optional`: a workload without a skills directory,
  e.g. `shell`, would otherwise refuse the kit). The runtime links it into every skills directory
  the composition declares (`~/.claude/skills`, omp-sbx's `~/.omp/agent/skills`);
  `register-mcp.sh` links it for agents whose directory the runtime does not know.
- Exactly ONE `agent-context` version: a kit declaring `@1` and `@2` creates fine but breaks
  `sbx env run` on the existing sandbox ("competing agent-context versions", sbx 0.51.0).
- `stage/usr/share/goversbx/register-mcp.sh` is both the install hook (before the agent reads its
  config) and the startup hook (fallback, and the path for agents installed after create; startup
  hooks run next to a live session, so the script is idempotent and rewrites no file whose content
  would not change). **It registers no goversbx endpoint.** For each agent it finds it removes the
  `goversbx-network` entry earlier versions wrote (that entry only), links the skill, and - only for
  the agents sbx does not wire its gateway into (pi, oh-my-pi, agy) - adds an `mcp-gateway` entry
  pointing at `$MCP_GATEWAY_URL` with `Authorization: Bearer <sentinel>`
  (`$MCP_SENTINEL_TOKEN_NAME`, default `proxy-managed`), unless the agent has an `mcp-gateway` entry
  already; without a gateway URL (or one that is not a plain http(s) URL) none is added. Agents that
  are not installed are skipped; a malformed existing config fails that agent's step loudly and is
  never overwritten, the others still run and the script exits 1. An agent installed after create is
  picked up on the next start, or by running the script once
  (`sbx exec <name> sh /usr/share/goversbx/register-mcp.sh`).
  - **Claude Code**: `claude mcp remove goversbx-network --scope user` when `~/.claude.json`
    mentions the old entry, plus a marker-wrapped "use goversbx for blocked hosts" rule in
    `~/.claude/CLAUDE.md` (user memory, always loaded; it names the tools without a prefix, says
    they come through `mcp-gateway` and to call `goversbx_setup` once when only that tool is there):
    the sandbox's own `CLAUDE.md` tells Claude to ask the user to run `sbx policy approval`, and on
    a real host Claude followed that instead of the skill. The kit's agent context does not help
    here - with `@1` and `@2` alike it only becomes a pointer under `## Kits` to
    `~/.claude/kits-agent-context/goversbx.md`.
  - **opencode**: removes the old entry from `~/.config/opencode/opencode.json` with `jq` (opencode
    is a standalone binary, no Node guaranteed; `jq` is only needed when there is such an entry);
    skill in `~/.agents/skills`.
  - **pi** (>= 1.0): the gateway entry goes into the user-level `~/.pi/agent/mcp.json` (a project's
    `.pi/mcp.json` is only read once trusted) with `"exposure": "direct"` (pi's default hides MCP
    tools from the model's tool list); skill in `~/.agents/skills`.
  - **oh-my-pi**: a `"type": "http"` gateway entry in `<agentDir>/mcp.json`. `<agentDir>` is
    profile-scoped: `~/.omp/agent` by default, `~/.omp/profiles/<name>/agent` under
    `OMP_PROFILE`/`PI_PROFILE`, `PI_CODING_AGENT_DIR` overrides the default, `OMP_AGENT_DIR` forces
    a path; the skill goes into its `skills/`.
  - pi and omp merges run with `node`, else `bun` (omp is a Bun app); with neither only the skill is
    linked.
  - **Antigravity CLI (agy)** (agy on PATH or `~/.gemini` present): merges `"mcp-gateway":
    {"serverUrl", "headers", "timeoutSeconds": 150}` into `mcpServers` of the global
    `~/.gemini/config/mcp_config.json` (`AGY_MCP_CONFIG`) with `jq` (native binary, no Node); never
    the workspace's `.agents/mcp_config.json`. A missing, 0-byte or blank file counts as `{}` (a fresh
    agy login leaves a 0-byte one); a non-empty invalid file is never overwritten; unchanged content
    is not rewritten. Skill in `~/.gemini/config/skills`. In `permissions.allow` of
    `~/.gemini/antigravity-cli/settings.json` (`AGY_SETTINGS`; MCP tools run in Ask mode otherwise)
    it allows the goversbx tools one by one, `mcp(mcp-gateway/<tool>)` - by name, not everything the
    gateway serves - and removes the old `mcp(goversbx-network/*)`; the file is created (mode 600)
    only if agy is installed. No rule block in `~/.gemini/GEMINI.md` until a real host shows agy
    follows the sandbox's "ask for sbx policy" text instead (spec 0009 M4/P3).
  - **git** (if installed): `git config --global credential.<gitlabUrl>.helper` answering `get`
    with `username=oauth2` + the GitLab placeholder (`store`/`erase` ignored), only when no scope
    has a helper for exactly that URL - never overwritten, nothing else in the git config touched.
- One registration shared by all sandboxes would carry no identity: the gateway calls from the
  host, and nothing a sandbox sends is substituted on the way. That is why the daemon registers
  `goversbx-<sandbox>` per sandbox with its own header secret, and why the kit has no part in it.
- The kit does not start the daemon, and cannot: kit hooks run inside the sandbox, while the daemon
  needs the host's `sbx` CLI and is the approval authority the sandbox must not control.
- Skill, agent context and the `CLAUDE.md` rule name tools without a server prefix: the tools
  arrive through the gateway, and the agent decides the prefix (Claude Code shows
  `mcp__mcp-gateway__request_network_access`).
- Header values are interpreted by some agents: pi and omp expand `${VAR}` and run `!command`,
  omp also substitutes a value that is exactly the name of a set env var, opencode expands
  `{env:VAR}`. The gateway sentinel written into pi's and omp's config must stay a plain word that
  is none of these (the script falls back to `proxy-managed` for anything else).

Verification state: `scripts/testing/test-launcher.sh` runs `register-mcp.sh` against fake homes
for every agent (old entry removed, gateway entry for pi/omp/agy, existing or malformed config,
rerun changes nothing). What was checked in real sandboxes and on a real host since 0.8.0 is in
`docs/status.md`.
