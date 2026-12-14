# Implementation status

Snapshot as of 2026-12-14, newest section first. This is the place to resume from. `docs/plan.md`
has the full history and rationale (dated revision sections); `AGENTS.md` has the conventions.

## GitLab credential e2e on the host: green after a test fix (2026-12-14)

The user ran the opt-in `GitLabCredentialTest` on the host (sbx 0.55.0, real gitlab.com,
`GOVERSBX_E2E_GITLAB_PROJECT=fabian.innoq/goversbx-spike`), twice.

**First run failed on a wrong test assumption, not a daemon bug.** Everything the test is about
worked: `request_credential` -> pending -> admin approve -> token minted with the user's `glab`
(catalog 741 permissions), the GitLab API answered 200 from inside the sandbox with the placeholder,
`download_code` and `push_code` each rotated to generation 2/3 with the previous token revoked, a
plain `git clone` and a plain `git push` (throwaway branch, deleted) worked through the kit's
credential helper, and the no-grant clone failed with "Approval required" and no prompt. The test's
last step requested `read_project` again after three rotations and expected "Still pending", but the
held credential covered it - the slice-1 contract ("Already held - no request was needed") answered
Approved at once, correctly (pinned by the contract suite). Fixed: step 4 now requests `create_branch`
(a catalog permission the sandbox does not hold, so it goes through the pending -> approve -> expire
-> 401 path), and `requestAndApprove` accepts an "Already held" answer as a valid outcome.

**Second run (2026-12-14): PASSED** (4m49s). Full path green: generation 1 (`read_project`, API 200),
2 (`download_code`, CLONE-OK), 3 (`push_code`, PUSH-OK), 4 (`create_branch`, approved with a
2-minute expiry) -> expired by the tick, the token revoked on gitlab.com, the API answered 401.
S17 and slice-2 S4 are verified on the host now.

Still open from the 0.8.0 list: `binaryTestNative`, M2 with a real `claude -p` turn, pi/oh-my-pi/
Antigravity through the kit's gateway entry, M3 (E1/E5/E10), the `e2e-*.sh` rewrite.

## Release 0.8.0 tagged (2026-12-14)

The user asked for the release with the host checks below still open. `CHANGELOG.md`'s section is
dated, everything of epic 0006 slice 1 is committed as "Release 0.8.0" and tagged `v0.8.0`; `main`
and the tag are pushed to `github`, the release workflow builds the native binary and runs the
contract suite against it on macOS (nothing is published if it fails). `binaryTestNative` could not
run in the dev sandbox: no GraalVM, and `api.foojay.io` is not allowed. `origin` (git.dhf.sk) was
not reachable from the sandbox and is not pushed. `v0.7.0` exists only as a local tag - 0.7.0 was
never published and does not work on sbx 0.55.0; do not push that tag.

The slice stays `implementing` until the host checks in the next section are done.

## sbx 0.55.0 breaks sandbox identity; epic 0006 slice 1 implemented (2026-12-09)

On sbx 0.55.0 no sandbox can be registered with goversbx 0.7.0: the proxy no longer substitutes
custom secrets over plain HTTP (also to `host.docker.internal`, docker/sbx-releases#931) and only
in bound headers. Measured in the nested dev sandbox (inner sbx now 0.55.0); details and evidence
E1-E14 in `docs/specs/0006-mcp-via-sbx-gateway/epic.md`.

**Decided (user, 2026-12-04)**: move to the sbx MCP gateway with one registration per sandbox;
from the next version only static-MCP sandboxes are served (breaking); no CA on the host; the
release notes state restrictions, reasons and changes plainly.

**Accepted (user, 2026-12-09)**: slice 1 with all five proposals as written (anchor with
`goversbx_setup`, detect-and-refuse foreign attachments, sbx >= 0.55.0 only, daemon on
`127.0.0.1`, version 0.8.0). `docs/specs/0006-mcp-via-sbx-gateway/slice-1.md` is `implementing`.

**Measured 2026-12-09** (nested dev sandbox, results in the slice): M1 (anchor in `~/.sbxenv.yaml`
makes every project static, merges with project servers), M4 (`sbx kit add` keeps mode and
registration), M5 (every sandbox name is a valid registration name), the gateway half of M2
(`tools/list_changed` reaches an open session about a second after the setup call) and M6 (a
repeated registration needs no sandbox restart: the repeated `sbx mcp load` reconnects the gateway
with the new secret - P10 got simpler).

**Implemented 2026-12-09, daemon half**:

- `SbxMcpGatewayPort` / `SbxCliMcpGatewayAdapter` replace `SbxCustomSecretPort` and its adapter:
  `mcp add` + `secret set` (stdin) + `mcp load`, `inspect`, `mcp rm` + `secret rm`.
- `SandboxIdentityService`: static guard before any sbx write (P2), one token per sandbox name,
  `refusalFor` on every tool call (dynamic later, foreign attachment - P4), cleanup of removed
  sandboxes at startup and every `GOVERSBX_IDENTITY_CLEANUP_SECONDS` (P8), problems for the dashboard
  (`GET /api/sandboxes/problems`, section "Sandboxes that need your attention").
- `McpContext`: second endpoint `/mcp/setup` with the one tool `goversbx_setup` (P3; counts, no
  names of other sandboxes). `Main`: bind `127.0.0.1` by default (P5), identity env vars gone (P9).
- Contract: `GatewayIdentityTest` (S3-S6), `SandboxIdentityTest` (S1, S2, S9); `FakeSbx` answers
  `inspect` (per sandbox) and `mcp`, and records the stdin of `secret set`.
- Docs: `CHANGELOG.md` 0.8.0 (the accepted release-notes text), threat model F5, version 0.8.0 in
  `build.gradle.kts` and `McpContext`.

**Implemented 2026-12-09, kit and launcher half** (S7, S8 in `scripts/testing/test-launcher.sh`):

- `goversbx setup` keeps the anchor `mcp.servers` entry next to the kit entry in `~/.sbxenv.yaml`
  (follows the port, rewrites 0.7.0's `daemonPort`/`daemonHost` args away, says that a changed URL
  needs new sandboxes); `setup`, `run` and `upgrade` refuse sbx < 0.55.0; `run`/`upgrade` tell a
  dynamic sandbox's user to recreate it; no daemon-port plumbing any more.
- Kit: no network rule, only the `gitlabUrl` arg. `register-mcp.sh` writes no goversbx endpoint,
  removes the old `goversbx-network` entry, and registers the sandbox's gateway (`mcp-gateway`) for
  pi, oh-my-pi and Antigravity, which sbx does not wire itself. Skill and agent context reworded.
- New helper subcommands `goversbx-daemon sbx-json mcp` / `registration`.
  `scripts/diagnose-substitution.sh` and `scripts/testing/HeaderEcho.java` are deleted.

**e2e suite rewritten and green on real sbx 0.55.0** (nested dev sandbox, 2026-12-09):
`./gradlew :daemon:e2eTest` - 57 tests, 49 passed, 0 failed, 8 skipped, 16m55s, sandboxes,
registrations and secrets removed. Sandboxes are created `--static-mcp goversbx --kit ...`, calls go
through `$MCP_GATEWAY_URL`. New: `ForeignAttachmentTest` (S10), `SandboxLifecycleTest` (S11, P8),
dynamic-sandbox refusals for `run` and `upgrade`. Skipped: `ClaudeAgentTest` (no Claude credentials
here), `GitLabCredentialTest` (its own skip logic), `AntigravityKitTest` (6; this sbx has no
`antigravity` agent). The harness starts the daemon from a per-run copy of the jar - a build
running next to the suite replaced the jar under a running daemon once.

**Three daemon bugs the first e2e run found, fixed** (details in the slice, "Found by the e2e suite"):
the `GET` stream sent no headers until its first event and the gateway hung on it
(`HeaderFlushingServlet`, contract test); registering inside the call that carried an unknown token
deadlocked with `sbx mcp load` (the pass now runs behind the answer, `requestRegistration`); sbx was
called without a timeout (120 s now, output to a file). S9 is amended: after a daemon restart a call
can fail once with the gateway's "session not found" until its next ping (10 s).

`./gradlew build` on the merged tree is green (unit, contract 106, launcher, kit packaging).
`README.md`, `AGENTS.md`, `CHANGELOG.md` (0.8.0) and the threat model (F5) describe the new design.
Nothing is committed.

**Not verified - needs the host:**

- M3: E1, E5, E10 on macOS.
- M2: a real `claude -p` turn that picks the tools up after `goversbx_setup`
  (`GOVERSBX_E2E_AGENTS=claude ./gradlew :daemon:e2eTest` runs `ClaudeAgentTest`).
- pi, oh-my-pi and Antigravity through the gateway entry the kit writes at startup (the install
  hook does not see `$MCP_GATEWAY_URL`); the agy permission rules `mcp(mcp-gateway/<tool>)`.
- `scripts/e2e-*.sh` were only edited mechanically; their steps 3-4b still call the daemon directly
  and fail against 0.8.0 until rewritten. `scripts/testing/record-client-fixtures.sh` still
  registers `goversbx-network` directly.
- The native binary: `./gradlew :daemon:binaryTestNative` was not run after these changes.

**Next**: host run (above); the tag was pushed without it on 2026-12-14.

## Release 0.7.0 prepared (2026-11-26)

Version is `0.7.0` in `build.gradle.kts` and `McpContext`; `CHANGELOG.md`'s Unreleased section is
now `0.7.0` (`scripts/release-notes.sh 0.7.0` prints it). Epics 0004 (slices 1 and 2) and 0009 are
committed with it and tagged `v0.7.0` locally, not pushed. `./gradlew check` and the launcher tests
were green in the dev sandbox (JVM only). Before the push the user runs on the macOS host:
`./gradlew :daemon:binaryTestNative` and the opt-in `GitLabCredentialTest` against gitlab.com.

**Decided 2026-11-26 (user)**: agy ships in 0.7.0 on S5 alone; S6 (real agy session, M3-M6) and
M5 without the skip-permissions flag are measured after the release.

## Epic 0004 slices 1 and 2 implemented: GitLab credential requests (2026-11-25)

`docs/specs/0004-credential-requests/slice-1.md` (status `implementing`) is implemented: the
`credentialaccess` context (domain, service, ports; adapters for GitLab over HTTP with the user's
token from `glab` or the dashboard setup, sbx custom secrets, `credentials.json`, the network host
via the new `NetworkAccessApi.allowHost`), four MCP tools, admin routes, the dashboard section, the
`AdminEventStream` move to `admin`, skill text, README, CHANGELOG (Unreleased → 0.7.0), threat
model, AGENTS.md. A security review (read-only agent) found nine issues; all are fixed and pinned
by tests (`CredentialHardeningTest` and unit tests). Findings 2 and 8 were fixed last, before 0.7.0:
a credential belongs to a sandbox incarnation (`sbx ls` id; a recreated sandbox's request retires
the old token instead of inheriting it), and every token id - pending revokes included - is saved in
`credentials.json` before it goes anywhere and retried after a restart (spec S20-S23).

Slice 2 (`slice-2.md`, accepted) is implemented too: the kit's `register-mcp.sh` sets a git
credential helper for the instance (kit arg `gitlabUrl`, default `https://gitlab.com`; only answers
`get` with `oauth2` + the placeholder; never overrides an existing helper for that URL), the
answers carry the provider's real API URL (`apiUrl` in the views), and the skill says to use plain
https git URLs. Launcher tests S1/S2 pin the helper (incl. `git credential fill`).

Verified here (dev sandbox, JVM only, 2026-11-25): `./gradlew check` green - `:daemon:test` 213
tests, `binaryTestJar` 95 (credential classes against `FakeGitLab`/`FakeGlab`/`FakeSbx`), the e2e
suite compiles, `bash scripts/testing/test-launcher.sh` green, `verifyKitSkills`. Earlier smoke
(before slice 2 and findings 2/8): the jar with fakes, a sandbox registered,
`list_credential_permissions` and `request_credential` over MCP, the request approved with one
permission unticked **in the dashboard in a real (headless) Chromium**, the agent's Approved answer
listing what was left out, the minted value only on `set-custom`'s stdin and in no log or state file.

**Not verified**: `binaryTestNative` (new routes, JSON types, `java.net.http`, the `sbx ls` id
lookup and the pending-revoke path in the native image), the opt-in e2e `GitLabCredentialTest`
(S17 + slice 2's S4) against real gitlab.com + sbx -
`GOVERSBX_E2E_GITLAB_PROJECT=fabian.innoq/goversbx-spike ./gradlew :daemon:e2eTest --tests
'run.fabian.daemon.e2e.GitLabCredentialTest'` on the host, register-mcp.sh under bash 3.2, and
M2's second run (glab refresh after the OAuth token expired; the user chose not to wait).
Building in a fresh dev sandbox needed network
grants for `services.gradle.org`, `plugins.gradle.org`, `plugins-artifacts.gradle.org`,
`repo.maven.apache.org`.

Seen along the way: omp's MCP client gave up on `request_network_access` after 30 s while the tool
itself waited up to the requested 120 s ("Request timeout after 30000ms"); with the tool's default
of 45 s an omp agent lost every decision that took longer than 30 s. Fixed: both request tools now
default to 25 s, and the skill says not to raise it (unit and contract suites still green).

**Decided 2026-11-24 (user)**: 0.7.0 ships slices 1 and 2 of epic 0004 together, and the two
security-review findings (recreated sandbox inherits a credential; failed revokes not persisted)
are fixed before it. Slice 2 is accepted (kit sets the git credential helper, kit arg `gitlabUrl`,
never overrides an existing helper, real API URL in the answers). After 0.7.0: spike 0006 and the
epic 0007 spike (Atlassian Cloud, several sites, OAuth app shipped by goversbx, action scopes are
enough). Epic 0005 (Matrix) has its answers too: encrypted reply (reaction switchable, off on
matrix.org), Rust helper acceptable, one approver, auto-open stays, `goversbx matrix setup`.

**Next**: the host runs above, then the user reviews and commits, version bump to 0.7.0
(`build.gradle.kts` + `McpContext`), release.

## Epic 0004 spec work (2026-11-24)

Epic 0004 (credential requests) is accepted (2026-11-24:
gitlab.com Free, own `glab` token, 8 h / max 7 days, project or group, own tool, auto-detect
`glab`, GitLab's own fine-grained permissions discovered through `list_credential_permissions`,
one token per sandbox rotated on every change). Its spike ran the same day on the host
(`scripts/diagnose-gitlab-credentials.sh`, sbx 0.54.0, glab 1.131.0): a fine-grained PAT is minted
with glab's OAuth token and revoked; git works through the proxy with the placeholder as Basic
password (sbx substitutes inside Basic since 0.32.0); rotation under the same placeholder works
live; `set-custom --env` does not reach a running sandbox; GitLab's GraphQL `accessTokenPermissions`
is the catalog (686 permissions, "Experiment"). Details: the epic's facts 2, 3, 5, 9, 10.

## 0.6.0 published, epic 0003 done (2026-11-24)

The second release run (43584518431, on the bash 3.2 fix) was green, launcher tests on the macOS
runner included; the GitHub release and the Homebrew formula went out on 2026-11-14. Epic 0003 and
its slices 2-4 are now `done` (slice 1 already was): what they were waiting for is the third host
run of `:daemon:e2eTest` (`LauncherSequenceTest` and `UpgradeTest`'s exec test included) and the
native run, both green before the tag. The blog post `docs/blog/goversbx-de.md` was held back for
this release and can go out now.

Open, none of it blocking:

- Not verified: `e2e-opencode.sh` step 4c, `e2e-claude.sh` on the host, step 5 (a real agent,
  needs `ANTHROPIC_API_KEY`) in every bash script; M8 (`kit add` under an attached agent session);
  whether omp-sbx's `omlx-provider.ts` survives the composition with `omp` + `omlx-mixin` (blocker
  A - they compose, the file was not checked).
- Epics 0005 (Matrix) and 0007 (Atlassian) have their questions answered (2026-11-24) and wait for
  their spikes; spike 0006 waits too - all three after 0.7.0. Epic 0008 (GitHub credentials via the
  user's own GitHub App, created by a dashboard click, key in the macOS keychain, installation
  tokens) has its answers (2026-11-25); its spike comes after 0.7.0, before Atlassian.
- Epic 0009 (Google Antigravity CLI `agy`, accepted 2026-11-25): `register_agy` in
  `register-mcp.sh` (`~/.gemini/config/mcp_config.json` via jq, empty file = `{}`, skill in
  `~/.gemini/config/skills`, permission `mcp(goversbx-network/*)`, no rule block unless measured),
  launcher tests green; **`AntigravityKitTest` S5 green on the host** (2026-11-25, user report:
  agent name `antigravity`, kit composes, entry/skill/permission written, identity flow works).
  Open: S6 with a real agy session (`GOVERSBX_E2E_AGENTS=agy`, needs agy's Google login) for
  M3-M6, and M5 without the skip-permissions flag. Ships with 0.7.0 unmeasured (decided 2026-11-26).

## Release 0.6.0 tagged (2026-11-14)

Version is `0.6.0` in `build.gradle.kts` and `McpContext`; `CHANGELOG.md` has the `0.6.0` section
and `scripts/release-notes.sh 0.6.0` prints it. Before the tag the user ran both on the macOS host
(sbx 0.53.0) and reported them green: `./gradlew :daemon:binaryTestNative` (first native build with
the `config` / `sbx-json` commands) and `./gradlew :daemon:e2eTest` (third run, after the exec
test's last change). An earlier native run had stopped at `nativeCompile` - Gradle could not start
`bin/native-image` of the GraalVM it had downloaded; what made the next run pass was not recorded.
Tag `v0.6.0` pushed; the release workflow builds, tests and publishes the GitHub release and the
Homebrew formula.

**First workflow run failed, nothing was published** (run 43577129372): launcher test S10 on the
macOS runner, `register-mcp.sh: line 128: syntax error near unexpected token '('`. macOS's `sh` is
bash 3.2, which cannot parse an apostrophe in a here-document inside `$(...)`; `check` had only run
on Linux. The rule text is now its own function, and the `sed -i` next to it (GNU/BSD differ) is a
temp file. Checked with bash 3.2 in a container: the old script fails with that message, the new one
runs. The tag was moved to the fix; **the launcher tests have still not run on macOS outside CI**.

## Epic 0005 drafted: remote approvals over Matrix (2026-11-14, spec only, uncommitted)

`docs/specs/0005-matrix-approvals/epic.md`, status `draft` - not accepted, nothing implemented,
nothing spiked. Requests as cards in one end-to-end encrypted Matrix room, decided from the phone;
a new `remoteapproval` context behind an `ApprovalChannel` port, and a published
`NetworkAccessDecisionApi` so that context can approve/deny. Two things are undecided and the spike
(slice 0) is there to settle them: **reactions are not encrypted in Matrix, also in encrypted
rooms, so a homeserver can forge an approval by reaction** (the draft proposes an encrypted reply
for approve, reaction only for deny or on a self-run homeserver), and **where the E2EE runs**
(Trixnity inside the native image vs. a Rust helper process on matrix-rust-sdk). Six open
questions for the user at the end of the epic. Web research only; no fact in it was measured.

## Gradle e2e suite on the host, sbx 0.53.0 (2026-11-14): 32 tests, 28 passed, 3 failed, 1 skipped

First complete run of `./gradlew :daemon:e2eTest` on the macOS host with slices 1-4 (2m30s, images
cached). **Passed**: `SbxCliContractTest` (incl. the `env plan` name line and the `inspect` JSON
shape), `ClaudeKitTest` (Claude Code with the v3 kit: `goversbx-network` connected, skill,
`CLAUDE.md` block), `ApprovalFlowTest`, `DaemonRestartTest`, the pre-registration test, and
**`UpgradeTest`'s kit-add test** - `goversbx upgrade` on a pseudo-terminal (BSD `script` works),
`inspect` lists the kit, a file in the home survives, "already has", `--refresh` without a terminal.

The three failures and what was done:

- **`LauncherSequenceTest` (both launcher tests): the tests, not the launcher.** They assumed the
  default agent is `claude`; the host's `~/.sbxenv.yaml` has `agent: omp` plus the omp-sbx kits, so
  the sandboxes were omp sandboxes and the Claude paths the tests check did not exist. The launcher
  itself did everything right on real sbx - `setup` kept the foreign agent and only set the port,
  `run` wrote the scaffold, planned, created with `--force`, registered without a warning and went
  to `env run`. The tests now set the machine's `~/.sbxenv.yaml` aside, let `goversbx setup` create
  a fresh one and restore the original afterwards (copy kept in the run dir). **Rerun on the host:
  both pass.**
- **`UpgradeTest` exec fallback: a real bug.** `sh: cannot open
  .../register-mcp.sh: Permission denied` - `sbx cp` kept the host file's mode (0600 in this working
  tree) and the agent was not its owner. `upgrade --exec` now runs
  `sbx exec -u root NAME chmod -R a+rX` on the copied payload before the script. **Rerun: the
  fallback itself works** - rule added, endpoint registered with Claude Code, daemon reachable,
  exit 0. The test still failed, on its own extra assertion that the skill is linked: a sandbox
  created without any mixin kit gets the host's shared skills store mounted **read-only directly at
  `~/.claude/skills`** (with a kit it is `/run/sbx/skills-shared`), so `ln` fails with "Read-only
  file system". `register-mcp.sh` now says `skill not linked: <dir> is not writable (the MCP tools
  work without it)` instead of leaking `ln`'s error, and the test accepts either outcome (S13 never
  asked for the skill). That last change has not been rerun.

Seen along the way: **goversbx composes with omp-sbx's `omp` workload and `omlx-mixin`** from the
user defaults ("assembling kit image from 3 kits", our install hook ran) - the open item since epic
0002. Whether `omlx-provider.ts` is intact in that composition (blocker A) was not checked.

**Second run (2026-11-14, 2m05s): 32 tests, 30 passed, 1 failed (the skill assertion above), 1
skipped.** The third run, after that change, was green (see the 0.6.0 section).

## Spike recorded: the goversbx endpoint through sbx's MCP gateway (2026-11-14)

`docs/specs/0006-mcp-via-sbx-gateway/epic.md` (status: spike, not started). The kit is generic except
for the per-agent MCP registration, which exists only because sbx's gateway loses the sandbox's
identity. Idea to test: one gateway registration per sandbox with the token as a host-side header
secret. First question, and the one that can end it: can a sandbox in dynamic mode attach another
sandbox's registration?

## Bash e2e scripts: admin token, node for pi, keyless config checks (2026-11-14)

First real run of `scripts/e2e-omp.sh` with the v3 kit on the host (sbx 0.53.0): the kit applied,
bun + omp installed, the sandbox reached the daemon, the raw placeholder triggered the registration
- and then step 4 failed with `jq: parse error` on every poll. Cause: **all four `scripts/e2e-*.sh`
called the admin API without the token** (the API is token-gated since the F3 fix; the scripts were
last run for real before that). Fixed in all four: the run's daemon gets `GOVERSBX_ADMIN_TOKEN`, its
own `GOVERSBX_STATE_DIR` under the run dir and `GOVERSBX_AUTO_OPEN_DASHBOARD=false`, and every admin
call sends the bearer token. **`e2e-omp.sh` then passed on the host (2026-11-14, sbx 0.53.0)**:
kit applied to a `shell` sandbox, bun + omp installed, daemon reachable, raw placeholder ->
registration -> pending under the real name -> approval -> `sbx policy allow` -> host reachable,
and identity isolation between the two sandboxes. That run did **not** look at omp's own
registration: the `mcp.json` and skill checks sat in step 5, which is skipped without
`ANTHROPIC_API_KEY`. They are step 4c now and run always (not yet rerun). Real `omp -p` (step 5)
has still never run with the v3 kit.

**`e2e-pi.sh` failed on the host at "node not found"**: the script assumed the shell image ships
node, and the `shell` workload is a published Debian kit without it since sbx 0.51. The script now
installs the current Node 22 from nodejs.org into `~/.local` when node is missing (allows
`nodejs.org:443` per sandbox) and has the same keyless step 4c as the omp script
(`~/.pi/agent/mcp.json`, skill in `~/.agents/skills`). **It then passed on the host (2026-11-14,
sbx 0.53.0)**, including 4c: Node 22.23.5 and pi installed in both sandboxes, the whole approval
chain, identity isolation, and **the kit's registration for pi verified** (`mcp.json` with the
placeholder header, skill linked). So pi with the v3 kit is confirmed up to the agent itself;
`pi --print` (step 5) needs `ANTHROPIC_API_KEY` and did not run.

**`e2e-opencode.sh` passed on the host too (2026-11-14, sbx 0.53.0)**, with the built-in `opencode`
workload: the kit composed with it, approval chain and identity isolation as above. Like the first
omp run it did not look at the agent's config (those checks were in the skipped step 5); the script
has a keyless step 4c now (`~/.config/opencode/opencode.json`, skill), not yet rerun. Worth watching
there: the opencode workload kit merges its own MCP gateway entry into the same file at startup.

**`e2e-omp.sh` rerun with step 4c passed (2026-11-14)**: `~/.omp/agent/mcp.json` has
`goversbx-network` with the placeholder header and the skill is in `~/.omp/agent/skills`. So pi and
omp are both confirmed with the v3 kit up to the agent itself.

Still open for the bash scripts: a rerun of `e2e-opencode.sh` for its new step 4c, `e2e-claude.sh`
on the host, and step 5 (a real agent) in all of them.

## Slice 4 implemented up to `check` (2026-11-13, uncommitted, e2e and native not run)

`goversbx upgrade [NAME] [--refresh] [--exec]` (spec `0003-sbx-env-native/slice-4.md`, accepted the
same day): `sbx kit add` onto an existing sandbox, `--exec` for sandboxes sbx refuses (network rule,
payload, `register-mcp.sh` by hand), and `goversbx run` hints at it for a sandbox without the kit.
`./gradlew check` is green (unit + contract for the new `goversbx-daemon sbx-json` helpers, 28
launcher checks). Verified by hand on real sbx 0.53.0 with the `shell` workload: upgrade with and
without a terminal, "already has", `--refresh`.

Measured for it (the slice's table): `inspect` JSON has `kits` and `created_version`; `kit add`
needs a terminal the first time, works on a stopped sandbox, and adding again refreshes without a
prompt; **an `sbx env` sandbox does not pick up a kit that joins the user defaults later**; on the
host, pre-0.51 sandboxes have no `created_version` and sbx refuses `kit add` for them in at least two
different ways (original kit path gone; "created before shell shipped as a kit").

**Not done**: e2e S11-S14 (`UpgradeTest`, compiled only - the macOS `script` form is untested),
`upgrade --exec` against a real sbx end to end, `binaryTestNative`, M8 (`kit add` under a live
session). The dev sandbox's inner sbx lost its Docker sign-in during the evening (`not signed in to
Docker`): it needs `sbx login` again before any sandbox can be created there.

## Slice 3 implemented up to `check` (2026-11-13, uncommitted, e2e and native not run)

On top of the uncommitted slices 1 and 2. `./gradlew check` is green.

- `goversbx-daemon config user-defaults|project-kits` (package `userdefaults`,
  `snakeyaml-engine` for positions only): the comment-preserving edit of `~/.sbxenv.yaml`.
- `scripts/goversbx` rewritten onto `setup` / `init` / `run` via `sbx env`, pass-through of every
  other verb, `goversbx sbx ...`; the old `run <agent> <path>` is refused.
- Tests: `UserDefaultsEditorTest`, `ConfigCommandTest` (unit), `binaryTest`'s `ConfigCommandTest`
  (contract), `test-launcher.sh` rewritten (19 checks, `fake-sbx` has `version` and `env`), e2e
  `LauncherSequenceTest` rewritten + `SbxCliContractTest` S25 (**compiled, not run**).
- Docs: README quick start and verb table, CHANGELOG (Unreleased), Homebrew caveats, AGENTS.md,
  threat model (goversbx writes sbx's user defaults; the repo-checkout caveat), `docs/vision.md` (new).
- **Not done**: `:daemon:e2eTest` on sbx 0.53 (S23-S25, and the whole suite there),
  `binaryTestNative` (S10 + slice 2's stdin path), the version bump to 0.6.0. (The blog post
  `docs/blog/goversbx-de.md` describes 0.6.0 since 2026-11-13 - do not publish it before the release.)

M10 is measured (slice-3 table): create fails on an existing sandbox, an approval at the prompt is
remembered, `--force` covers one invocation only - no change to the flow. A first host run of the
e2e suite on 0.53.0 failed in its setup (`sbx create`: image pull timed out), before any test ran.

**Next**: run `:daemon:e2eTest` when image pulls work again (or on the host), then
`binaryTestNative` on the host; user reviews and commits slices 1-3; bump to 0.6.0; slice 4.

## Slice 3 spec drafted, sbx 0.53.0 (2026-11-13)

`docs/specs/0003-sbx-env-native/slice-3.md` is a **draft**: `goversbx setup` / `init` / `run` on
`sbx env`, thin CLI, 25 scenarios. The user accepted all five proposals the same day (keep the
shadowed verbs + `goversbx sbx ...`, free-text agent question, always scaffold, `run` flags
`--agent/--name/--force`, sbx >= 0.51); one measurement (M10) is missing before acceptance.
**sbx 0.53.0 is stable since 2026-11-11** (0.52 skipped, 0.54.0-rc4 out); the dev sandbox's sbx was
upgraded to it by hand (`dpkg -i`). Its `sbx env plan` behaviour is measured in the slice's table
(M1-M9). **Not done on 0.53: any sandbox creation and the e2e suite** - the image pull stalled on a
downlink of a few KB/s that afternoon; the outer policy now also allows Docker Hub's R2 blob host.
The epic's D2, D4 and D6 carry dated amendments for what the slice corrected.

**Next**: measure M10 and run `:daemon:e2eTest` on 0.53
when the network allows; slices 1 and 2 are still uncommitted and still await the host run.

## Epic 0003 slices 1 and 2 implemented (2026-11-10, uncommitted working tree)

Epic 0003 is accepted (all questions answered; decisions in its epic.md). Done in the working tree,
**nothing committed**:

- **Slice 1 - project host sets removed** (`slice-1.md`, done): the `projecthosts` context,
  `.goversbx/network.yaml`, profiles, `host-set-requests`, multi-host requests and the instant
  approval of already-granted hosts are gone; a request is one host again.
- **Slice 2 - one v3 kit** (`slice-2.md`, implementing): `sandbox-kit/kits/goversbx/` replaces the
  four v2 kits (one `register-mcp.sh` for Claude, opencode, pi, omp; skill via `agent-skill@1`); the
  launcher uses it and lost `--goversbx-kit`; the daemon passes the identity token with
  `--value-stdin` and adds `--no-input` to every sbx call. **goversbx now needs sbx >= 0.51.**
- Verified here: `./gradlew check` green; `./gradlew :daemon:e2eTest` green against sbx 0.51.0 in
  the nested dev sandbox (5m58s, all classes, `ClaudeAgentTest` skipped).
- Not verified: `binaryTestNative` (new stdin code path in the native binary); the e2e suite on the
  macOS host; pi and omp with the v3 kit (`scripts/e2e-*.sh` adapted mechanically, not rerun);
  composition with omp-sbx's `omp` + `omlx-mixin`; the dashboard in a browser after the removal.
- The dev sandbox's sbx was upgraded by hand to 0.51.0 (`dpkg -i` of the release .deb).

**Next**: user runs `./gradlew :daemon:e2eTest` and `:daemon:binaryTestNative` on the host and
reviews the diff; then slice 3 (`goversbx setup` / `init` / `run` via `sbx env`, thin wrapper, old
`run <agent> <path>` form removed) needs its slice spec, then slice 4 (`upgrade`). Version 0.6.0
ships with slice 3. Epic 0004 (credential requests, GitLab) is still a draft with five open questions.

## Plan 2026-11-10: sbx 0.50/0.51 changes, epics 0003 and 0004 drafted (nothing implemented)

**sbx 0.51.0 (2026-11-03) breaks goversbx:** built-in agents are now published v3 kits and v1/v2
kits can no longer be combined with them, so `goversbx run claude ...` and the e2e suite's
`sbx create --kit goversbx-claude claude` fail on 0.51. The fix and the new usage model are
`docs/specs/0003-sbx-env-native/epic.md` (draft): one agent-agnostic v3 mixin `goversbx`
(`agent-skill@1`, `agent-context@2`, one MCP registration script for all agents), kept once in
`~/.sbxenv.yaml` and checked by `goversbx setup`, `goversbx run` = scaffold `sbxenv.yaml` + `sbx env`,
`goversbx upgrade` for existing sandboxes of the current directory, every other verb passed to sbx.
Rides along: `set-custom --value-stdin`, `--no-input`. Epic 0002 is superseded by it.
`docs/specs/0004-credential-requests/epic.md` (draft) plans the next feature: the agent requests a
credential (GitLab first), the human approves/narrows, the daemon mints a scoped expiring project
access token and attaches it to that sandbox via `sbx secret set-custom --sandbox`.
**Measured the same day (nested sbx 0.49.1): an MCP server registered via `sbx mcp add` and reached
through the sandbox's MCP gateway gets the identity placeholder RAW** - the gateway calls upstream from
the host and bypasses the sandbox proxy that substitutes it; the direct path substitutes as always.
So the kit keeps registering the endpoint in the agent (epic 0003 D8 has the setup and table).
**sbx 0.51.0 now runs in the nested dev sandbox** (release `.deb` + `dpkg -i`; apt has only 0.49.1) and
most of epic 0003's slice 0 is measured there (its Evidence table E1-E11): the v2 kits are refused
with `claude`; a v3 `goversbx` probe kit builds, composes with `claude`, delivers the skill via
`agent-skill@1`, env via args and MCP via an install hook; identity works on the direct path and is
lost through the gateway (also for a `command` server); `agent-context@1/@2` only yield a pointer file,
so the `CLAUDE.md` marker block stays; `sbx kit add` works on v3 sandboxes but needs a terminal.
Also measured (E12-E15): `~/.sbxenv.yaml` merges with a project file including a `lifecycle.initialize`
host command that could start the daemon (asks on every run unless `env.rememberHostCommands=true`;
epic D9 - the user decided against autostart); a kit declaring both agent-context versions breaks `sbx env run` on an existing
sandbox, so the kit declares one.
**Project host sets (epic 0001) are dropped** (user decision): removal is slice 1 of epic 0003; a
workspace kit with network rules was measured as an alternative and rejected (E16-E19: the plan shows no
hosts and the agent can extend the kit for its next incarnation).
The probe kit lived in the session scratchpad only - nothing of it is in the repo.
**Next**: user answers the open questions of 0003 (6) and 0004 (5); then the 0003 spike.

## Update 2026-10-26: the omp-sbx launcher was deleted, blocker B went with it

`~/IdeaProjects/omp-sbx` commit `ddc2bf1` removed `omp-sbx`, `omp-sbxenv`,
`omp-sbx-mcp-import` and `sbx-preflight.sh` (~1330 of 2400 lines). They all existed to defend a
shared host `~/.omp` mounted into every sandbox; that mount is gone, so each sandbox owns its own
`~/.omp`, seeded from the kit image. Native `sbx` covers what the launcher hand-rolled - naming
(`omp-<basename>`), config layering (`~/.sbxenv.yaml` merged beneath `./sbxenv.yaml`, verified),
and skills (shared store mounted read-only via `agent-skills@1`).

Measured on sbx **v0.49.2**, not inferred:

- **Blocker B no longer applies.** A v2 kit shipping `files/home/.omp/**` stages cleanly when
  nothing mounts the host `~/.omp`. Its rejection of option C in spec 0002 is void - see the
  amendment at the top of `docs/specs/0002-goversbx-omp-kit-v3/epic.md`.
- **Blocker A still stands**, retested on 0.49.2: with a v2 kit attached, `omlx-provider.ts` is
  absent while the v2 kit's own files land. So a kit that composes with `omlx-mixin` must still
  be v3.
- **New: `sbx kit add` refuses the mix outright.** v2 kit onto the v3 omp sandbox →
  `cannot mix v3 kits with v1/v2 kits in one sandbox; compositions are single-format`. So
  `goversbx-omp` cannot join an omp sandbox by any route — silent wipe at create, hard error on
  add. `README.md` §"The sbx kits" now records both failure modes; the error string it used to
  quote no longer appears on 0.49.2. Also found: `kit add` of a v3 kit needing new permissions
  cannot be confirmed non-interactively — it says `pass --force`, and there is no such flag.

That leaves one question deciding whether this epic survives at all: **does the MCP gateway
forward the `X-Goversbx-Sandbox-Name` placeholder?** If it does, skills via the native store plus
MCP via `sbx mcp add` / `--static-mcp` mean `goversbx-omp` needs no kit, and spec 0002 closes
without a port. Status stays draft until then.

## Epic 0002 drafted: `goversbx-omp` as a kit v3 mixin (2026-10-24)

`docs/specs/0002-goversbx-omp-kit-v3/` (`epic.md` + `slice-1.md`), **draft, awaiting acceptance**;
nothing implemented. Why: two blockers proven against a real sbx 0.49.1 host, both properties of the
v2 kit *form* - (A) a v2 kit in the composition wipes every v3 mixin's image content (the omp-sbx
oMLX extension silently disappears next to `goversbx-omp`, in either order; the sbx binary says
"mixin composition is accepted in the schema but not yet applied by the runtime"), and (B) a kit
that ships `files/home/.omp/**` cannot coexist with a host-mounted `~/.omp` - `sbx create` dies with
`error: failed to run sandbox container`, which is exactly what `omp-sbx` mounts. Full evidence and
minimal repros: `docs/handoff-goversbx-omp-v3.md`.

Three facts measured today that changed the shape of the port (epic's Evidence table):
**descriptor filename is free in v3** (any root `*.yaml` with `schemaVersion: "3"` is picked up;
v2 needs `spec.yaml`/`spec.yml` - `sbx kit validate <dir> --offline` probes), so the descriptor is
`goversbx-omp.yaml` and `--kit-arg goversbx-omp.daemonPort=…` keeps working unchanged; **the
offline path cannot validate a v3 kit** ("v3 source kit … no kit builder configured"), so the first
`sbx kit validate` of the ported kit is also this host's first kit build (`sbx-kit-builder`, not
created yet); and **v3 has no `environment:` block** - the two `GOVERSBX_DAEMON_*` vars move to
`args.<name>.env`, which scenario S4 pins on a real sandbox.

**Next**: user accepts the spec (five open questions in `epic.md`: env mapping, descriptor name,
the skill write onto the host's `~/.omp`, reporting blocker A upstream, version 0.5.0), then
slice 1.

## v0.4.0: slice 2 of epic 0001 done (2026-10-24)

e2e scenarios 9 and 10 green on the host (real launcher with a no-attach sbx wrapper: the set was
pending before the sandbox's first MCP call, approval made example.com reachable, the agent's request
was approved at once). Fix after the run: the launcher tees `sbx create`'s output so its progress is
live. Released as 0.4.0 (published 2026-10-24, release notes from CHANGELOG for the first time, tap
updated). The first tag run failed in `launcherTest` on the macOS runner: its `$TMPDIR` ends in "/",
so the test's paths had a doubled slash the daemon normalizes away (b691ac7 fixes the test, the
launcher was fine); the tag was moved to that commit since nothing had been published. **Next**: slice 3 (trust on first use: hash-pinned auto-apply) needs its
spec first.

## Slice 2 of epic 0001 implementing (2026-10-24, superseded by the entry above)

Spec `docs/specs/0001-project-host-set/slice-2.md` (accepted, user took every proposal). Question 4
verified on the host (sbx 0.49.1): a secret set right after `sbx create` is substituted on the first
call (the sandbox is `running` right after create). Built: `goversbx run` for a new sandbox does
`sbx create` -> `POST .../register` -> `POST .../host-set-requests?format=text` (lines printed as
`goversbx: ...`) -> `exec sbx run <name>`; name from `--name`, else parsed from "Created sandbox
<name>", else an `sbx ls` diff; an existing sandbox gets the trigger (404 silent) before attaching;
nothing ever blocks the session. Daemon: `?format=text` on the trigger endpoint (unit + contract
test). New test level `launcher`: `scripts/testing/test-launcher.sh` (fake-sbx now names sandboxes
like sbx, records workspaces and calls, `FAKE_SBX_CREATE_FAIL`), wired into `check` as
`:daemon:launcherTest`, 9 checks green. **Next**: run
`./gradlew :daemon:e2eTest --tests 'run.fabian.daemon.e2e.LauncherSequenceTest'` on the host
(scenario 9, real launcher with a no-attach sbx wrapper; set host must be blocked), then set the spec
to done and release 0.4.0 (CHANGELOG "Unreleased" is written).

## v0.3.0 released (2026-10-23)

Tag `v0.3.0` (commit be98004) ran the release workflow green on the macOS runner (check +
`binaryTestNative`, so the native image has metadata for the new YAML/projecthosts paths), the GitHub
release carries `goversbx-0.3.0-darwin-arm64.tar.gz`, and the tap formula points at it. Daemon, MCP
server info and the four kits are 0.3.0. **Next**: `brew upgrade goversbx` + restart the host daemon
(existing sandboxes keep working; a project file only takes effect for a sandbox registered after
the restart, or via the explicit trigger), then slice 2 (launcher trigger).

## Slice 1 of epic 0001 done (2026-10-23, e2e green on the host, released as v0.3.0)

The e2e suite ran green on the user's macOS host against sbx 0.49.1 (27 passed, `ClaudeAgentTest`
skipped as usual, 1m23s): the project file raised one set on re-registration, approval ran
`sbx policy allow` and `example.com` answered 200 from `-a` only, the explicit trigger reported
`ALL_GRANTED`, the agent's request for the granted host was approved at once. **Both spec questions
are answered**: a second `policy allow` for the same host prints "Already covered in policy local"
with exit 0 (idempotent), and `policy allow network a,b --sandbox` creates one rule per host, prints
one line per host, both hosts reachable. So `SbxCliPolicyAdapter` now applies a set with ONE call
(comma list, each host's line as its outcome) and falls back to per-host calls only if that fails
(`FakeSbx.failPolicyFor` matches inside a comma list; contract tests pin both shapes). Also removed a
stray `hostSet` JSON property Jackson had derived from a view method (seen in the e2e output).
`./gradlew check` green (108 unit, 77 contract).

Independent check in the nested dev sandbox (2026-10-23, agent-driven, two e2e runs): run 1 proved
the set flow against the inner sbx (daemon log: "Host set of 1 host(s) ... is pending", then
`policy allow network example.com --sandbox ...-a succeeded`) and failed only in
`lsReportsASandboxAsRunningWhileACommandRunsInIt`: its background `sbx exec` first had to start the
idle sandbox (49 s there) and overran the 60 s wait - fixed in 4f9c649 (wait 3 min, like
`Sandbox.sh`). Run 2 hit an inner-sbx infrastructure error when `sbx exec` restarted the idle `-a`
("cannot start sandbox: start runtime: 500 ... docker daemon failed to start inside the sandbox"), so
`ProjectHostSetTest` failed 3 times there as a consequence (no MCP call reached the daemon; the
comma-list test on `-b` still passed). Not a daemon defect; the host run is the green reference.
**Next**: the user looks at a set in the dashboard
once (scenario 14), bump the version (kit specs 0.2.7, MCP server info 0.2.7, README says 0.2.8
unreleased), release, then slice 2 (launcher trigger: `goversbx run` registers the sandbox right
after `sbx create` and calls `POST /api/sandboxes/{name}/host-set-requests`).

## Slice 1 of epic 0001 implemented (2026-10-23, superseded by the entry above)

The user settled the spec's open questions (unified request entity; profiles only in the config
dir; verify sbx idempotency and the comma list, use the comma form right away if it works). Built
against `docs/specs/0001-project-host-set/slice-1.md`, all its scenarios have tests:

- `networkaccess`: `NetworkAccessRequest` now has `hosts` + `origin` + per-host `HostGrant`s (an
  agent request is a set of one); the service keeps `grantedHosts` per sandbox name (in memory),
  `createHostSetRequest` (leaves out granted hosts, one pending set per sandbox+source),
  `forgetGrants` (new incarnation), approval applies per host via
  `SbxPolicyPort.allowNetwork(sandbox, hosts)` (the seam for the comma form), an approved set
  resolves pending singles of that sandbox, a request for a granted host is answered at once
  (`decidedBy = "goversbx"`, only a `decided` event). F3 guard moved into the domain
  (`LocalTargetGuard`), applied on every path; the MCP tool lost its own copy.
- `sandboxidentity`: `sbx ls` rows carry `workspaces` (`ListedSandbox`); every NEW incarnation is
  announced (`SandboxRegistrationListener`, `RegisteredSandbox`); the admin register endpoint looks
  the name up and announces it too; `findRegistered(name)` for the explicit trigger.
- New context `projecthosts`: `YamlHostSetSource` (jackson-dataformat-yaml, tree model, strict,
  symlink-free, 64 KiB, 100 hosts), `ProjectHostSetService`, admin
  `POST /api/sandboxes/{name}/host-set-requests` (201/200/400/404).
- UI: a set is one row with every host listed, "project host set" badge, source + profiles,
  "Approve all"; notifications only for pending requests; per-host failures shown.
- Tests: unit (YAML source, service, controller, domain, identity events), contract
  (`binaryTest/ProjectHostSetTest`, 14 tests incl. restart and SSE; `FakeSbx.failPolicyFor`), e2e
  (`e2eTest/ProjectHostSetTest` @Order(5): T1 via re-registration, approval -> reachable from `-a`
  only, explicit trigger, and the comma-list verification on `-b`;
  `SbxCliContractTest.policyAllowNetworkTwice...` for idempotency; `ClaudeAgentTest` moved to
  @Order(6); new knob `GOVERSBX_E2E_SET_HOST`, default `example.com`, must be blocked beforehand).
- **Next**: run `./gradlew :daemon:e2eTest` (nested dev sandbox or host). If the comma-list test is
  green, switch `SbxCliPolicyAdapter` to one `sbx policy allow network a,b,c --sandbox` call per set
  and update the spec's decision 3; if the idempotency test fails, treat "already exists" as applied.
  Then open the dashboard once by hand for scenario 14's rendering, bump the version, release.
  Slice 2 (launcher trigger) is next in the epic.

## Spec-driven development; epic 0001 "project host set" (2026-10-23, spec only)

From now on a feature starts as a spec under `docs/specs/` (convention: `docs/specs/README.md`;
epic + shippable slices, Given/When/Then scenarios each tied to a test level). The first epic,
`docs/specs/0001-project-host-set/`, lets a project declare its standard hosts in
`.goversbx/network.yaml` (plus user-supplied profiles in `~/.config/goversbx/profiles/`) so a new
sandbox gets them with one human decision instead of one request per host. Decision: the daemon
resolves the file at sandbox registration and raises one host-set request (slice 1), the launcher
becomes the trigger (slice 2), approved file hashes are pinned for auto-apply (slice 3). Shipped
host lists are deliberately deferred (auto-updating lists are a supply-chain vector, frozen lists
go stale while grants are permanent). **Next**: the user reviews `slice-1.md` and its four open
questions; on `accepted`, implement slice 1 against its scenarios.

## E2E suite + nested sbx dev sandbox unblocked (2026-10-21, inner docker-sbx 0.49.1)

**New: `./gradlew :daemon:e2eTest`** (`daemon/src/e2eTest`, package `run.fabian.daemon.e2e`) - the
end-to-end suite against a REAL sbx, replacing `scripts/e2e-claude.sh` as the primary e2e check (the
bash scripts stay for pi/omp/opencode). Same black-box shape as `binaryTest`, but the daemon runs in
real mode against the real CLI, and the agent side runs *inside* real throwaway sandboxes created
with the Claude kit, through the sbx proxy. One shared fixture (`E2eEnvironment`), classes in
`@Order`:

1. `SbxCliContractTest` - the installed sbx still has the shape the daemon assumes (`ls --format json`
   fields, `secret set-custom` flags, `policy allow network --sandbox`), every kit validates.
2. `ClaudeKitTest` - what `sbx create --kit` installed: daemon reachable via the kit's allow-list,
   `claude mcp list` connected, `~/.claude.json` carries the placeholder header + daemon URL (kit arg
   `daemonPort` applied), skill, `~/.claude/CLAUDE.md` rule, proxy env present.
3. `ApprovalFlowTest` - blocked before; raw placeholder -> "registering" + `set-custom` for both
   sandboxes; pending request under the REAL name; approve -> `sbxApplied`, tool says Approved, host
   200 from `-a` and still blocked from `-b`; `-b`'s request arrives as `-b`; denial leaves the host
   blocked and runs no `policy allow`; `check_network_access_status` polling; wildcard and bare
   `localhost` refused without creating requests.
4. `DaemonRestartTest` - after `stop`+`start` with the same state dir the first call works (no "please
   retry"); with `sandbox-registrations.json` deleted the stale token triggers re-registration and the
   retry works (second `set-custom` in the log).
5. `ClaudeAgentTest` (`@Tag("agent")`, only with `GOVERSBX_E2E_AGENTS=claude`) - real `claude -p`,
   prompt without "goversbx", must create the request itself.

Knobs: `GOVERSBX_E2E_*` (see `E2eConfig`), report `daemon/build/reports/tests/e2eTest`, logs and the
daemon state in `daemon/build/e2e/<run>/`. Sandboxes `goversbx-e2e-<run>-{a,b}` are removed at the
end unless `GOVERSBX_E2E_KEEP=1`; a refused workspace mount falls back to a workspace-less `-a`.

**First real run (2026-10-21, inner sbx 0.49.1, Linux arm64): the whole chain works on 0.49.1** -
kit-created sandboxes WITH a workspace bind mount, kit allow-list reaches the daemon, `claude mcp
list` connected, reactive registration, proxy substitution to the real name, approval ->
`sbx policy allow ... --sandbox` -> HTTP 200 from `-a` only, identity isolation, denial, polling,
refusals, restart durability and recovery. Finding (sbx 0.49.1 behavior, not a daemon bug): **an idle
sandbox - nothing attached, no `sbx exec` in flight - goes to `stopped` within about a minute**, and
`sbx exec` starts it again on demand. So at the first reactive registration `sbx ls` listed only the
sandbox whose call was in flight; the idle `-b` was skipped (correctly: a stopped sandbox cannot be
calling) and got registered on its own first call. The suite's first version expected both to be
registered in one round and `-a` to be "running" at rest; both expectations were relaxed to what sbx
actually does (`lsReportsASandboxAsRunningWhileACommandRunsInIt` pins the part the daemon relies on).

**Third run: green - 27 passed, 1 skipped (`ClaudeAgentTest`, needs Claude credentials in the inner sandbox; `GOVERSBX_E2E_AGENTS=claude` on the host), 7m28s, sandboxes removed.** Second finding (second run): `sbx ls --format json` can
print `WARN: docker hub refresh lock held by another process: context deadline exceeded` - on stderr,
as far as observed (the daemon, which reads stdout only, parsed every `sbx ls` of the run); the suite's
first wrapper merged the streams and tripped over it. `Sbx` now keeps them apart and the contract test
parses stdout alone, so it fails only if sbx ever puts such a warning on stdout - which would break the
daemon's registration too.

### Nested sbx dev sandbox: unblocked (supersedes "Paused" below)

`goversbx-dev` was recreated with `--nested` on sbx 0.49.1. Inside it (this run): `apt-get install
docker-sbx` (0.49.1), `sbx login` (run in the background by the agent, device code relayed to the
user), `sbx policy init balanced`. **The 2026-10-14 "Docker account not enrolled" conclusion was
wrong.** sandboxd's "policy load failed: auth token rejected" / "administrator settings are
unavailable" (which disables `sbx kit validate`, `--kit`, workspace mounts and local allow rules) was
the OUTER sandbox's policy blocking `hub.docker.com` and `api.docker.com` (found via `strings
/usr/bin/sbx`: the token exchange goes through `hub.docker.com/v2/auth/token`). Approving
`login.docker.com`, `api.sandboxes-cloud.docker.com`, `hub.docker.com`, `api.docker.com`,
`auth.docker.com` through goversbx and `sbx daemon restart` fixed all of it: kit validates, per-sandbox
allow rules work, no setting is "unavailable". Inner sandboxes' egress also passes the outer proxy, so
the e2e target hosts (`example.org`, `example.net`) and the image pull hosts (`registry-1.docker.io`,
`auth.docker.io`, `production.cloudfront.docker.com`) had to be approved there too. The Gradle build
in a fresh incarnation needs `services.gradle.org`, `release-assets.githubusercontent.com`,
`plugins.gradle.org`, `plugins-artifacts.gradle.org`, `repo.maven.apache.org`.

## Durable sandbox registrations (2026-10-15, 0.2.8, not yet released)

The user's requirement: losing sandbox registrations on a daemon restart is not acceptable. Before,
the token -> name map and the "already registered" set were in-memory only; every restart (upgrade,
`goversbx stop && start`, reboot) made each sandbox's next call fail with "please retry", cost one
`sbx ls` + `sbx secret set-custom` per sandbox, and an agent that had already used its ~3 retries
gave up. (The 2026-10-14 dogfooding note below claiming "no please-retry after a restart is
expected" was wrong - the secret in sbx survived, the daemon's knowledge of it did not.)

- New driven port `sandboxidentity.application.port.SandboxRegistrationStore` (`load`/`save` of a
  `RegistrationState`: `name@id` incarnations + token -> name) and adapter
  `adapter.persistence.FileSandboxRegistrationStore`: one versioned JSON file,
  `~/.local/state/goversbx/sandbox-registrations.json` (`GOVERSBX_STATE_DIR`, next to
  `admin-token`), owner-only permissions, temp-file + atomic rename, Jackson tree model (no
  reflection on our types, so no new native-image metadata). Unreadable/malformed/other-version
  file -> logged, treated as empty, replaced by the next save.
- `SandboxIdentityService` loads the state in its constructor and saves after every successful
  registration (reactive and admin-endpoint); failed registrations are not saved. `Main` wires the
  file store and logs its path; the convenience constructors (tests) use a no-op store.
- Verified: unit tests for the store (round trip, permissions, missing/corrupt/foreign file, bad
  entries, unwritable path) and the service (restart via a shared store resolves the old token with
  no second `set-custom`; a recreated sandbox is registered again after a restart; explicit
  registration persisted; failure not persisted; lost store falls back to re-registration), and two
  black-box contract tests that stop and restart the real daemon process on the same state dir:
  the restarted daemon logs "Restored 1 sandbox registration(s)", answers the old token's call with
  a pending request under the right sandbox name with zero sbx calls, and a deleted state file
  self-heals via one re-registration. `./gradlew check` (58 unit + 63 contract tests) green.
  `binaryTestNative` could not run in this sandbox (no GraalVM) - the release workflow runs it.
- **Next**: release v0.2.8; restart the host daemon and confirm a registered sandbox's first call
  after the restart creates a request straight away (no "please retry" in the daemon log).

## Native binary contract tests + enforced metadata (2026-10-14, not yet released)

v0.2.0's native binary failed with real Claude Code: `initialize` carries capability objects
(`roots`, nested `elicitation.form/url`) the bash smoke test never sent, so the tracing agent never
saw `McpSchema$ClientCapabilities$RootCapabilities` deserialized. Fixed and made structural:

- `McpSchemaReflectionFeature` (`--features`) registers every `McpSchema` type at native build time.
- `daemon/src/binaryTest`: black-box contract suite (55 tests) against a daemon process + `FakeSbx`
  (scriptable sbx recording exact argv). Admin UI byte-for-byte, admin API incl. 400/404/409, SSE,
  raw MCP (4 protocol versions, both tools, schema validation, sessions, GET stream ended by
  DELETE), a capability matrix generated from the SDK's own records, the MCP Java SDK client,
  replay of traffic **recorded from real Claude Code 2.1.300, pi 1.2.0 and opencode 1.19.0**
  (`client-fixtures/`, `scripts/testing/record-client-fixtures.sh` + `record-mcp-traffic.py`),
  sbx failure injection (ls/set-custom/policy exit 1, malformed JSON, missing binary), 25
  concurrent blocked calls, SIGTERM shutdown. Replaces `daemon-smoke.sh`/`native-metadata.sh`.
- It found a second native-only bug the smoke test couldn't: **every MCP error response was a 500**
  in the binary (Claude Code's `server/discover` probe, session-less requests) - Jackson serializing
  an exception needs `Throwable` reflection.
- **Metadata generation is enforced in Gradle**: `nativeCompile` depends on `nativeMetadata` (the
  suite against the jar under the tracing agent -> `build/native-metadata/`, passed via
  `configurationFileDirectories`). No generated metadata is committed any more. Verified from a
  clean slate: trace 55/55 -> compile -> `binaryTestNative` 55/55 (1m22s); unchanged inputs are
  UP-TO-DATE; `./gradlew check` without GraalVM runs the suite against the jar (25s).
- Found while writing it (behavior pinned, not changed): the MCP SDK validates tool arguments
  against the input schema before the handler (missing `reason`, `timeoutSeconds` 0/121 never reach
  it); the MCP GET stream sends its headers only with the first event or when the session ends.
- `scripts/package-release.sh` (and so the release workflow) runs `check` + `binaryTestNative`.
- Launcher (`scripts/goversbx`): a port held by a process that accepts but never answers is now
  "taken" (with an `lsof` hint) instead of "free"; a repo-checkout daemon runs from a copy of the jar.
- **Next**: release v0.2.1 (the macOS runner runs the same chain); the user's brew install is on the
  broken v0.2.0.

## macOS installer: native binary + Homebrew tap (2026-10-14, v0.2.0 released)

Goal: `brew install` on Apple Silicon, no JVM. Decided with the user: public GitHub repos for the
code and the tap (Homebrew can't download from the private <private-git-host> without a custom download
strategy), arm64 only.

- **Native daemon** (`./gradlew :daemon:nativeCompile`, GraalVM CE 25.0.4 / native-image, plugin
  `org.graalvm.buildtools.native` 1.1.14): 43 MB standalone binary, builds in ~30 s. Metadata from
  the tracing agent over `scripts/testing/daemon-smoke.sh` (new: drives health, the admin UI's
  static files, the admin API, SSE, MCP initialize/tools/list/both tools, reactive registration
  and approval against `fake-sbx`) plus a hand-written `public/**` glob. **Verified here on Linux
  arm64**: all 16 smoke checks pass on the native binary, also with the binary copied alone (the
  `libmanagement_ext.so` native-image emits next to it isn't needed). Found on the way: the SSE
  endpoint only streams for `Accept: text/event-stream` (browsers' EventSource send it; plain curl
  gets an empty 200) - the test sends the header, the daemon is unchanged.
- **Launcher** (`scripts/goversbx`) now has an installed layout: native `goversbx-daemon` next to
  it (or `GOVERSBX_DAEMON_BIN`), kits in `../share/goversbx/kits` (or `GOVERSBX_KITS_DIR`), resolves
  its own symlinks by hand (bash 3.2/macOS), new `version` command; the repo checkout still runs the
  jar. `--goversbx-kit` now lists opencode too.
- **Release tarball** (`scripts/package-release.sh`): native build + smoke test + `goversbx-<v>-
  <os>-<arch>.tar.gz`. Verified the Linux tarball unpacked, through a symlink, with an empty
  `PATH`-ish env: `version`, `start` (native daemon), admin UI 200, `status`, `stop`.
- **Homebrew**: `packaging/homebrew/goversbx.rb.template` (installs into `libexec`/`pkgshare`,
  `bin/goversbx` env script with `opt_` paths, `brew services` launchd service with
  `GOVERSBX_SBX_DRY_RUN=false`, caveats, a `test do` that boots the binary on free ports) and
  `render-formula.sh`. Checked: renders, `ruby -c` OK, rejects a bad sha256. **Not** run through a
  real `brew install` yet - Linuxbrew here needs `ghcr.io`, which couldn't be requested because the
  host's goversbx daemon was down at the time.
- **CI** (`.github/workflows/release.yml`): tag `v*` -> macos-15 runner, setup-graalvm, package +
  smoke test, GitHub release, push rendered formula to `fabian-dot-run/homebrew-goversbx` over SSH
  with a write deploy key on the tap (secret `HOMEBREW_TAP_DEPLOY_KEY`; GitHub's host key pinned,
  not keyscanned). Checked locally against a bare repo: the first release creates `main` in the
  empty tap, a re-run with an unchanged formula is a no-op. Never run on GitHub yet. Public repos:
  `fabian-dot-run/goversbx` (history rewritten before publishing: author `mail@fabian.run`, no
  Docker username or private git host) and `fabian-dot-run/homebrew-goversbx` (empty).
- **Released v0.2.0** (2026-10-14): dry run then tag; macOS arm64 native build + all 16 smoke
  checks green on the runner, GitHub release with tarball + sha256, formula pushed to the tap via
  the deploy key, formula sha256 matches the published tarball. `brew install` worked on the user's
  Mac.
- **First `goversbx run` after the brew install failed** - not the native binary: the user's old
  repo-checkout JVM daemon still held 8787/8788, broken because the jar had been rebuilt under it
  (this sandbox writes to the host checkout; lazy class loading -> `NoClassDefFoundError:
  ManagedSelector$Accept` on every accept). It accepted connections but never answered, and the
  launcher's port check read curl's timeout (exit 28) as "free", started the native daemon, which
  couldn't bind, and showed the old daemon's log spam. Fixed in the launcher (not yet released):
  only curl exit 7 counts as a free port, with an `lsof` hint; a repo-checkout daemon runs from a
  copy of the jar in the state dir, so rebuilds can't break it.

## MVP verified end to end with Claude Code (third real run, 2026-10-14, sbx v0.48.0)

`scripts/e2e-claude.sh` on the user's macOS host, real `sbx`, real Claude Code in throwaway
sandboxes - every functional check passed:

- reactive registration (`sbx ls` + `sbx secret set-custom --host localhost`) after the first
  "please retry";
- the proxy substitutes the shared placeholder: the pending request carried the **real** sandbox name;
- approval -> daemon's `sbx policy allow network <host> --sandbox <n>` ("Added rule ... [tcp]") ->
  the host became reachable from that sandbox (HTTP 200);
- identity isolation: a second sandbox with the **same** placeholder arrived under its own name
  (sandbox-scoped secrets don't collide despite being keyed by placeholder, #230);
- real Claude Code (`claude -p`): MCP server `✔ Connected`, tool called, request arrived with the
  real name, Claude received "Approved", host reachable afterwards. The earlier "Error POSTing to
  endpoint: EOF" did not recur (cause never pinned down; it appeared only in the run where secrets
  were registered with the wrong `--host`).

The run's only 2 FAILs were the script's own `sbx policy ls <n> | grep <host>` check: v0.48 prints a
summary ("allow 12 hosts from ...") instead of hosts. Fixed: it now tries `policy ls --format json`
and otherwise only notes it - the reachability check is the proof.

## sandbox-kit is a real sbx kit - verified on the host (fourth real run, 2026-10-14)

`sandbox-kit/kits/goversbx-{claude,pi,omp}/` are sbx v2 **mixin** kits. `scripts/e2e-claude.sh`
now validates the kit (`sbx kit validate`), creates both sandboxes with
`sbx create --kit sandbox-kit/kits/goversbx-claude ...` and installs nothing by hand - and every
check passed on the user's host:

- `sbx kit validate`: valid; the v2 mixin composes with the built-in `claude` agent, our install
  command runs after the claude kit's own (`kit=goversbx-claude, user=agent`), the startup fallback
  is queued;
- the kit's `permissions.network.allow` (`localhost:8787`, `host.docker.internal:8787`) alone lets
  the sandbox reach the daemon - no `sbx policy allow` by hand;
- `claude mcp list`: `goversbx-network ... ✔ Connected`; skill at
  `~/.claude/skills/goversbx-network-access/SKILL.md`;
- the whole MCP/identity/approval flow from the MVP run, including real Claude Code, unchanged.

**Found in interactive use afterwards:** asked to `curl spiegel.de`, Claude followed the sandbox's
own `CLAUDE.md` ("Approval required -> ask the user to run `sbx policy approval ...`") and only used
goversbx when told to. Fix (not yet run on the host): the Claude kit now also writes an always-loaded
rule into `~/.claude/CLAUDE.md`; the skill description names the proxy's 403 messages and says to use
it instead of the sbx approval commands, and tells the agent to request redirect targets
(`spiegel.de` -> `www.spiegel.de`) as separate hosts. e2e step 5 now uses a natural prompt that
doesn't mention goversbx ("curl https://<host> and tell me the final HTTP status code"), run from
the workspace, and FAILs if Claude doesn't create a goversbx request on its own. The sandbox's AI
file sits next to the workspace (`<parent>/CLAUDE.md`, plus `kits-agent-context/`), which is why
the earlier search for the mixin's `kits-memory` file looked in the wrong place.

The daemon itself can't be started by a kit (kit hooks run inside the sandbox; the daemon needs the
host's `sbx` CLI and must stay outside the sandbox's control). Instead, the host launcher
`scripts/goversbx run [--goversbx-kit claude|pi|omp] <sbx run args>` starts the daemon in the
background if needed (builds the jar when stale, real mode, `~/.local/state/goversbx/`), then execs
`sbx run --kit ...`; `start|stop|status|logs` manage the daemon. Checked here against `fake-sbx`
(new/existing sandbox, pi kit, non-default port -> `--kit-arg`, foreign process on the port); **not
yet run on the host** - it relies on `sbx run` accepting `--kit` like `sbx create` does.

**Found next (host, `scripts/goversbx run`):** a sandbox removed and created again under the same
name (`test-goversbx`) was never re-registered - the long-running daemon remembered the *name* as
registered, but the new incarnation had lost its sandbox-scoped secret, so every call got "please
retry" (7x `sbx ls`, no `set-custom` in the log) until Claude reported the daemon as unreachable.
Fixed: the daemon remembers registrations by `sbx ls` name **and id**; the retry answer tells the
agent to stop after ~3 tries and point the user at the daemon log; `scripts/goversbx` warns when
the running daemon is older than the code. (Encouraging side note: in that session Claude did reach
for goversbx on its own.)

**Notifications (2026-10-14):** the admin UI subscribes to `GET /api/events` (SSE: `ready`,
`created`, `decided`) and, once the user enables notifications, shows one browser notification per
new request with Approve/Deny actions from a service worker (`sw.js`); notifications close when the
request is decided elsewhere. The daemon side is a listener API in `networkaccess.api`
(`NetworkAccessListener`, `NetworkAccessService.subscribe`) - the hook for later channels (native
macOS, Telegram). Verified: unit + SSE integration tests, and a curl run against the real daemon
(MCP call -> `created` -> approve -> `decided`, tool returned "Approved"). Browser: headless Firefox
157 via Playwright against the real daemon - live indicator, service worker active, pending row
appears without reload, exactly one notification per request (title "<sandbox> wants <host>",
reason as body, tag = request id, actions approve/deny, requireInteraction), closed again after the
approval, request moves to "Decided". Headless Firefox has no OS notification backend
(`showNotification` -> `NS_ERROR_FAILURE`), so that run recorded the notification calls instead; the
UI now catches that error and tells the user to check the OS notification settings; a "Send test
notification" button checks the browser -> OS path on its own.

**Dogfooded in this repo's own sandbox (`claude-goversbx`, 2026-10-14, Firefox on macOS):** asked to
`curl spiegel.de`, Claude used goversbx on its own (no mention of it in the prompt), requested the
redirect target `www.spiegel.de` as a second host, got HTTP 200. A later request (`httpbin.org`)
arrived as a real Firefox notification and was approved from it. Findings:
- The first attempt showed no notification because the daemon/UI hadn't been restarted yet (old
  build without the event stream); fine after the restart.
- `httpbin.org` stayed blocked after the approval: "Blocked by local rule" - a local sbx **deny**
  rule (probably from a declined sbx approval during earlier diagnostics) wins over goversbx's
  allow, yet the daemon reported "Approved". Possible follow-up: detect conflicting deny rules after
  `sbx policy allow` and report them instead of plain "Approved".
- ~~No "please retry" on the first call after a daemon restart is expected: the sandbox-scoped
  identity secret lives in sbx and survives the daemon.~~ Wrong - the daemon's token map didn't
  survive, so every restart did cost a retry. Fixed on 2026-10-15 (durable registrations, see top).

**Next steps**: restart the daemon (`scripts/goversbx stop && scripts/goversbx start`), then rerun
`scripts/e2e-claude.sh` on the host (unprompted goversbx use); pi/oh-my-pi end to end (their
kits exist, never applied with real sbx); then the out-of-scope items (persistence, revocation, admin authn).

### How we got there

**Diagnostic result (`scripts/diagnose-substitution.sh`, sbx v0.48.0, user's host):** for plain-HTTP
traffic from a sandbox to `host.docker.internal:<port>`, `set-custom --host localhost` and `--host **`
are substituted; `--host host.docker.internal` and `--host *.docker.internal` are **not**; `--host`
with a port is rejected (`expected host or IP without scheme/port`). Custom header names are
substituted, not just `Authorization`; HTTPS (httpbin.org) works too. `--env` must match
`^[A-Z_][A-Z0-9_]*$`. curl and Node POSTs worked before and after registration, including with a
`--host host.docker.internal` secret present, so the EOF Claude saw is not reproduced by that alone.
Fix: the daemon registers with `--host localhost` (new default for `GOVERSBX_IDENTITY_TARGET_HOST`).

**Second real run (after the `--host` fix):** registration now succeeds (`sbx secret set-custom
--sandbox <n> --host host.docker.internal ...` exits 0), but the daemon still receives the **raw
placeholder** from both test sandboxes - the proxy does not substitute it on plain-HTTP requests to
`host.docker.internal:8787`. Also new: once the secrets existed, Claude's `claude mcp list` reported
`! Connected · tools fetch failed — Error POSTing to endpoint: EOF` (it was `✔ Connected` in the
first run, when registration had failed) - the registered secret seems to change how the proxy
handles that host. Open hypotheses: the proxy keys plain-HTTP traffic to the host as `localhost`
(the network rule also had to be `localhost:8787`), or substitution only happens on intercepted
HTTPS. `scripts/diagnose-substitution.sh` tests exactly that: one sandbox, a header-echo server on
the host (`scripts/testing/HeaderEcho.java`), one secret per `--host` variant (`host.docker.internal`,
`localhost`, both with port, `*.docker.internal`, `**`), an HTTPS control against httpbin.org, an
`Authorization` variant, and curl vs. Node POSTs before/after registration.

## Automated E2E test

```bash
scripts/e2e-claude.sh            # on the host; needs sbx, java 21+, curl, jq
```

Builds and starts the daemon for real, creates two throwaway Claude sandboxes (`<name>` with a tmp
workspace, `<name>-b` without), lets them reach the daemon, then checks every link with PASS/FAIL:
placeholder -> "please retry" + registration via `sbx ls`/`sbx secret set-custom` -> pending request
carrying the **real** sandbox name (i.e. proxy substitution works) -> auto-approve via the admin
API -> `sbx policy allow` applied and visible in `sbx policy ls` -> host reachable. Step 4b checks
that a request from `<name>-b` arrives as `<name>-b`: both sandboxes share the same placeholder,
and sbx keys custom secrets by placeholder (docker/sbx-releases#230), so this proves sandbox scoping
keeps them apart. Then the same flow with real Claude Code (`claude -p ... --allowedTools
mcp__goversbx-network`) on a second host. Registration is limited to the two test sandboxes
(`GOVERSBX_IDENTITY_SANDBOX_PATTERN`), so the host's other sandboxes are not touched. Removes the
sandboxes (and, best effort, their secrets) and stops the daemon at the end. Knobs: `TARGET_HOST`,
`CLAUDE_TARGET_HOST` (default `example.org`/`example.net`, must be blocked beforehand),
`SKIP_CLAUDE=1`, `KEEP_SANDBOX=1`; logs under `~/.cache/goversbx-e2e/<sandbox>/`.

**First real run (2026-10-14, user's macOS host)** got through steps 1-3 - `sbx create`, `sbx exec`,
`sbx policy allow network localhost:8787 --sandbox`, sandbox -> `host.docker.internal:8787`, the
proxy env in the sandbox, `sbx ls --format json` all work as assumed - and failed at registration:
`sbx secret set-custom` has no `--target` flag (`error: unknown flag: --target`); the current flag is
`--host` (confirmed by a real invocation in docker/sbx-releases#650; `--target` came from an older
example in #7). Fixed in `SbxCliCustomSecretAdapter`. That run also showed the daemon registering
*every* running sandbox on the host (`claude-goversbx`, `omp-secret-manager`, ...) - all failed on
the flag, so nothing changed - which led to the new `GOVERSBX_IDENTITY_SANDBOX_PATTERN` filter.

Checked from inside a sandbox (no real `sbx` here) against the stub `scripts/testing/fake-sbx`,
which now rejects unknown `set-custom` flags like the real CLI: happy path all PASS with unrelated
sandboxes present (they get no secret); substitution disabled -> FAIL "no pending request ...
placeholder is not being substituted"; placeholder-keyed collision simulated -> FAIL "request has
the OTHER test sandbox's name ... approvals would go to the wrong sandbox". Also checked: the Claude
kit install (`claude mcp list` -> Connected) and the exact `claude -p` prompt/`--allowedTools`
against a local daemon. The daemon logs successful sbx calls at INFO, which the script uses.

If step 4b fails for real (secrets collide despite `--sandbox`), the likely fix is a per-sandbox
placeholder derived from the sandbox name in each kit startup script (e.g.
`goversbx-ph-$SANDBOX_NAME`), with the daemon recognizing any `goversbx-ph-*` value as unregistered -
still unforgeable as long as a sandbox-scoped secret only applies to that sandbox's own traffic.

## pi, oh-my-pi, opencode: e2e scripts + new opencode kit (2026-10-14)

Extends the automated e2e approach (`scripts/e2e-claude.sh`) to the other three agents, continuing
the backlog item "pi/omp end to end (kits exist, never applied with real sbx)" plus a new opencode
kit. **Not yet run against a real sbx host** (blocked here by the nested-sbx pause above) - mechanics
only, checked against `scripts/testing/fake-sbx` (same smoke-test method the claude kit used before
its first real run) and, for the install steps, for real in this sandbox (not against a real sbx
sandbox, just the bare command).

- `sandbox-kit/kits/goversbx-opencode/` (new): opencode is a **built-in sbx agent**
  (`sbx create --help` lists it alongside claude), so this kit mirrors `goversbx-claude`'s
  install+startup pattern rather than pi/omp's startup-only one. Facts sourced from opencode's own
  docs (`anomalyco/opencode`, `packages/web/src/content/docs/{mcp-servers,config,skills,cli}.mdx`,
  fetched via `gh api`): global MCP config `~/.config/opencode/opencode.json` under `"mcp"`, a
  remote entry needs `"type": "remote"` + `url` (+ `headers`); header values interpolate
  `{env:VAR}` (not pi/omp's `${VAR}`), so the hardcoded placeholder is sent verbatim; skills are
  discovered from `~/.agents/skills/<name>/SKILL.md` among other locations - the same path the pi
  kit already uses, so the kit reuses it (added to `syncKitSkills`'s `kitSkillDirs` in
  `sandbox-kit/build.gradle.kts`); one-shot run is `opencode run "<msg>" --auto` (auto-approves
  permissions not explicitly denied); `opencode mcp list`/`mcp ls` lists configured servers and
  connection status (unlike pi/omp, which have no such subcommand). No Node/Bun guarantee (opencode
  ships as a standalone binary), so the merge script (`register-opencode-mcp.sh`) uses `jq` instead
  of `node -e`, skipping gracefully if `jq` is absent. Verified locally: merges into an empty
  config, preserves an existing unrelated `mcp` entry and other top-level keys, and fails loudly
  (doesn't overwrite) on malformed JSON.
  - **First real run found a schema bug**: `sbx kit validate` failed with `cannot unmarshal !!seq
    into string`. `setup.install[].command` MUST be a **string** (`sh -c <string>`, shell
    metacharacters work) while `setup.startup[].command` MUST be a **list<string>** (exec-style
    argv) - this kit had the pi/omp kits' list form in its `install` entry too (`docker/
    sbx-kits-contrib` `spec/SPEC-v2.md` §5.6, confirmed via `gh api`; the claude kit's install
    commands already used the (correct) string form, which is why only this new kit hit it - pi/omp
    only ever use `startup`). Fixed.
- `scripts/e2e-pi.sh`, `scripts/e2e-omp.sh`, `scripts/e2e-opencode.sh` (new): same shape as
  `e2e-claude.sh` (daemon, two throwaway sandboxes, curl-driven MCP identity/approval flow, 4b
  identity-isolation check), with per-agent differences only in sandbox creation and step 5 (real
  agent). pi/omp have no sbx built-in agent, so both layer their kit onto a `shell` sandbox and the
  script installs the agent itself (not the kit's job) before the kit's startup script can configure
  it. Both default `TARGET_HOST`/`PI_TARGET_HOST` etc. need pre-blocking like `e2e-claude.sh`'s;
  step 5 needs `ANTHROPIC_API_KEY` and auto-skips without it (mirrors `SKIP_CLAUDE`, but opt-out by
  default rather than needing the flag, since a stray CI/dev run is more likely to lack a key than
  to want to skip on purpose).
  - pi: `npm install -g @earendil-works/pi-coding-agent` - confirmed for real in this sandbox
    (`registry.npmjs.org` approved via goversbx): installs cleanly, `pi --version` -> 1.2.0, cleaned
    up afterward. `pi --print "<msg>"` is the one-shot flag (pi docs); MCP tools with
    `exposure: "direct"` (the kit already sets this) are declared to the model regardless of
    `--tools`, so no extra scoping flag is needed for the goversbx tool to be visible.
  - omp: **not** omp's own `curl -fsSL https://omp.sh/install | sh`, even though that's its
    documented default - confirmed for real that its prebuilt-binary fallback resolves a freshly
    signed, randomly-named `*.r2.cloudflarestorage.com` URL on every run (different bucket subdomain
    each time), so there is no stable host a goversbx approval or `sbx policy allow` could ever
    pre-authorize. Confirmed `npm install -g @oh-my-pi/pi-coding-agent` alone doesn't work either:
    it installs, but the package's own `bin` is a `.ts` file (`"bin": {"omp": "src/cli.ts"}`) that
    needs bun to execute - `omp` then fails with `env: 'bun': No such file or directory`. The script
    instead installs bun (`curl -fsSL https://bun.sh/install | bash`, a stable host - confirmed
    working) then `bun install -g @oh-my-pi/pi-coding-agent` (omp's own "Bun (recommended)" method -
    confirmed for real: `omp --version` -> `omp/18.10.4`, and it reads `ANTHROPIC_API_KEY` as
    expected). `omp -p "<msg>"` is the one-shot flag; `yolo` is omp's **default** approval mode
    (auto-approves read/write/exec), so a plain `omp -p` run never blocks on an interactive prompt -
    no extra flag needed. omp has no CLI subcommand to list MCP servers headlessly (`/mcp list` is
    an interactive slash command only), so the script checks `~/.omp/agent/mcp.json` directly
    instead.
  - opencode: no install step (built-in sbx agent, like claude).
- Mechanics confirmed with `scripts/testing/fake-sbx` (all three scripts, `SKIP_PI=1`/`SKIP_OMP=1`/
  `SKIP_OPENCODE=1`): daemon start, kit validate, sandbox create, network reach, the full curl-driven
  identity/registration/approval/policy-allow/reachability flow, and the 4b identity-isolation
  check all pass. For pi/omp this used the real install commands (fake-sbx's `exec` runs for real
  locally, unlike a real sandboxed container) - the smoke test actually installed and then removed
  pi and omp/bun in this dev sandbox each time, which is how the CDN-host finding above was made.
- `./gradlew check` passes (includes `verifyKitSkills` for the new opencode kit).

**First real run (2026-10-14, user's host, sbx):** `scripts/e2e-omp.sh` failed at step 2 twice,
fixed between runs, not yet re-tried for real:
- Run 1: `curl -fsSL https://bun.sh/install | bash` got a plain 403 inside the sandbox - the omp
  kit's `permissions.network.allow` only covers the daemon host, not general internet access, and
  this host's sbx policy doesn't allow it by default either. Fixed: the script now runs `sbx policy
  allow network <host>:443 --sandbox <name>` for the install hosts itself, proactively, right after
  creating each sandbox - the same fallback pattern step 3 already used for daemon reachability.
  Applied to both `e2e-omp.sh` (`bun.sh`) and `e2e-pi.sh` (`registry.npmjs.org`, which a prior host
  run already needed per the note above - now automated instead of a manual prerequisite).
- Run 2 (after that fix): `bun.sh` and `github.com` were now allowed, but bun's own installer
  downloads the actual release asset from `github.com/oven-sh/bun/releases/...`, which 302-redirects
  twice - confirmed with a real `curl -L -D -`: `github.com` -> `release-assets.githubusercontent.com`
  (a signed, time-limited URL, but a **fixed hostname**, same CDN Gradle's wrapper download used
  earlier in this session - unlike omp's own installer's per-release-random R2 subdomain). Added
  `release-assets.githubusercontent.com` to the script's proactive allow-list too.
- Run 3 (after that fix): bun itself installed fine this time, but `bun install -g
  @oh-my-pi/pi-coding-agent` then failed with `GET https://registry.npmjs.org/... - 403` - bun
  fetches the package from the npm registry same as pi's plain `npm install` does, and that host
  was only in `e2e-pi.sh`'s allow-list, not `e2e-omp.sh`'s. Added `registry.npmjs.org` there too.
- Re-verified mechanics with `scripts/testing/fake-sbx` after all three fixes (real bun+omp install,
  cleaned up afterward each time) - passes. `e2e-omp.sh` itself not yet re-confirmed for real on the
  host after the registry.npmjs.org fix.

**`scripts/e2e-opencode.sh` passed end to end on the user's host (2026-10-14)**, after one more real
bug: `sbx kit validate` failed with `cannot unmarshal !!seq into string` - `setup.install[].command`
must be a **string** (`sh -c <string>`), not the list form `setup.startup[].command` requires
(`docker/sbx-kits-contrib` `spec/SPEC-v2.md` §5.6); this kit's `install` entry had copied the
pi/omp kits' list form, which only ever appears under `startup`, so neither of those kits had hit
it. Fixed (string form), confirmed on a real sbx host.

**`scripts/e2e-pi.sh` also passed end to end on the user's host (2026-10-14)**, no further fixes
needed: kit validate, daemon, sandbox create + pi install (both sandboxes), kit's
`permissions.network.allow` reaching the daemon, the full curl-driven identity/registration/
approval/`sbx policy allow`/reachability flow (daemon log shows the real `sbx policy allow network`
output this time, not a dry run), and 4b's identity-isolation check all passed. Step 5 (real `pi
--print`) auto-skipped as designed (`ANTHROPIC_API_KEY` not set).

**Remaining**: re-confirm `scripts/e2e-omp.sh` for real after its `registry.npmjs.org` fix (not yet
independently re-run), then step 5 with `ANTHROPIC_API_KEY` for all three (the actual
autonomous-tool-use proof - the one thing none of these runs have exercised yet).

## Paused: nested sbx dev sandbox (2026-10-14)

**Paused by the user (2026-10-14):** the goal was letting the agent test independently instead of
needing a host run each time - not re-proving the core flow, which is already verified end to end
on the real host (see "MVP verified end to end" and "sandbox-kit is a real sbx kit" above, including
with real Claude Code). Blocked on a Docker Sandboxes account-enrollment issue outside this
repo's/agent's control (see the last bullet below). Not worth pursuing further for now; resume only
if that account issue gets resolved independently. The inner sbx install itself stays in
`goversbx-dev` (KVM, `docker-sbx`, login all still work) in case it's useful later.

Goal: let the agent test against a real `sbx` itself instead of handing every host run to the user.
`claude-goversbx` (the current dev sandbox) has no KVM (`kvm: HYP mode not available`). sbx has an
experimental nested-virtualization option (docker/sbx-releases#497, macOS Apple Silicon M3+; the
user's Mac is an M5):

```bash
# on the host
sbx settings set feature.sandbox-nested '{"enabled":true}'
scripts/goversbx run --name goversbx-dev --nested claude ~/IdeaProjects/goversbx
# fallback if `sbx run` doesn't take --nested:
#   sbx create --nested --kit sandbox-kit/kits/goversbx-claude --name goversbx-dev claude ~/IdeaProjects/goversbx
```

Plan inside `goversbx-dev` (an agent resuming here should do this):
1. Check `/dev/kvm` exists (and `dmesg | grep -i kvm` doesn't say "HYP mode not available").
2. Install the Linux sbx (arm64 Ubuntu deb; README: `curl -fsSL https://get.docker.com | sudo
   REPO_ONLY=1 sh && sudo apt-get install docker-sbx && sudo usermod -aG kvm $USER`). Request the
   needed hosts through goversbx - this sandbox has the kit.
3. The user runs `sbx login` once (`! sbx login`), if required.
4. Run an inner daemon against the inner sbx (other ports, e.g. 9787/9788) and the e2e script with
   `SBX=sbx` against inner sandboxes. Then: deny-rule detection, pi/omp kits.

Caveat: the inner sbx is the Linux build, so proxy details (e.g. `host.docker.internal` seen as
`localhost`) may differ from macOS; the user's host stays the reference for final confirmation.

**Progress (2026-10-14, inside `goversbx-dev`):** steps 1-2 done.
- Step 1: `/dev/kvm` exists, `dmesg` shows no "HYP mode not available" - nested virtualization is
  working (the host's `sbx settings set feature.sandbox-nested` + `--nested` run succeeded).
- Step 2: installed `docker-sbx` 0.48.0 via apt, matching the host's version. `ports.ubuntu.com`
  and `download.docker.com` were blocked by the sandbox's default-deny policy; requested both
  through goversbx (`request_network_access`) and got approved rather than asking the user to run
  `sbx policy allow` by hand. `usermod -aG kvm` from the README wasn't needed/possible: no `kvm`
  group exists on this image, but `/dev/kvm` is already owned `agent:agent` with rw for the owner,
  so the `agent` user has access as-is.
- Step 3: `sbx login` needed a human (device-auth against Docker). The user ran `! sbx login` after
  `login.docker.com` was approved through goversbx; signed in as `<docker-user>`.
- Step 4: built the daemon jar inside `goversbx-dev` (`./gradlew :daemon:shadowJar`) - the jar from
  the host's prior builds was already present (direct git workspace mode), but Gradle itself still
  needed its wrapper distribution and plugin resolution, which chained through several hosts, each
  requested via goversbx: `services.gradle.org` -> redirects through `github.com` ->
  `release-assets.githubusercontent.com` (actual zip); `plugins.gradle.org` -> `plugins-artifacts.gradle.org`
  for the shadow plugin. Build succeeded once all four were approved.
  - The inner sbx's own global network policy was uninitialized (`sbx policy ls` -> "global network
    policy has not been initialized"); ran `sbx policy init balanced` - this only affects sandboxes
    nested inside `goversbx-dev`, not the outer sandbox or the host.
  - `scripts/e2e-claude.sh` picked up the **outer** sandbox's `SANDBOX_NAME=goversbx-dev` env var as
    its default test-sandbox name (collision risk) - must pass an explicit `SANDBOX_NAME=...` when
    running it from inside a goversbx sandbox.
  - **Blocker found:** `sbx kit validate`/`sbx create --kit <local-dir>` fails with `load kit
    policy: read kit.allowedSources: administrator settings are unavailable` (daemon log:
    `error_category":"connection_refused"` talking to a local "administrator settings" backend).
    This is Docker Desktop's admin-console sync component, which doesn't exist in this headless
    Linux CLI-only install - not a goversbx network block, and not something fixable from inside the
    sandbox. **This blocks kit-based testing entirely on the inner sbx** (no local/git/OCI kit can
    be validated or used with `--kit`), so `sandbox-kit/kits/goversbx-claude` can't be exercised
    here; the host remains the only place that can test kits for now.
  - Fallback: plain `sbx create --name <n> claude <workspace>` (no `--kit`) works - this skips kit
    resolution entirely, so it can still exercise the core MCP/identity/approval flow manually
    (like the "Manual MVP test runbook" below), just without the kit's automatic install.
  - Pulling the base image needed two more goversbx approvals: `registry-1.docker.io` /
    `auth.docker.io` (plain 403 "Approval required", not a Docker Hub permission issue despite the
    daemon log saying `registry_access_denied` - that's just how sbx reports a proxy-blocked pull)
    and `production.cloudfront.docker.com` (the CDN host actual registry blobs 307-redirect to -
    `curl -L` against a manually-fetched registry token showed this). After all four, `docker/
    sandbox-templates:claude-code-docker` pulled and a **workspace-less** `sbx create --name N
    claude` (no `--kit`, no path) succeeded end-to-end (image pull, container start).
  - **Second blocker, same root cause:** `sbx create --name N claude <any-path>` (a workspace bind
    mount) fails for every path tried (the outer sandbox's own `/Users/fabian/...` path, and a
    fresh `/home/agent/...` dir inside `goversbx-dev` itself): `403 Forbidden: mount policy denied:
    ... fs:mount:read denied: no applicable policies ... fs:mount:write denied: no applicable
    policies`. No `sbx policy allow fs`/`mount` subcommand exists to grant this locally - filesystem
    mount authorization is evaluated the same way as `kit.allowedSources` (administrator-settings-
    backed), so it's unavailable for the same reason. Only workspace-less sandboxes can be created
    on this inner sbx.
  - **Third blocker, same root cause:** tried the core identity/approval flow manually, without a
    kit, using workspace-less sandboxes and an explicit `sbx policy allow network <host>
    --sandbox <n>` (standing in for the kit's `permissions.network.allow`). That allow itself was
    rejected: `error: allow network rule: network policy for "localhost:9787" is managed by your
    organization; local allow rules are not applied`. Confirmed with a direct `curl -v` from inside
    a nested sandbox to `host.docker.internal:9787`: `403 Blocked by org policy` - the exact phrase
    our own CLAUDE.md says goversbx cannot lift.
  - **Correction after the user confirmed the inner sbx's Docker account (`<docker-user>`) is individual,
    not an org account:** the "managed by your organization" wording is misleading boilerplate, not
    a real org. The daemon's own audit log confirms it (`org_id:"" org_name:""` on every session).
    Traced the actual cause: `strings /usr/bin/sbx` found the policy/governance client talks to
    `https://api.sandboxes-cloud.docker.com`; that host was itself blocked by the **outer**
    sandbox's goversbx policy (`curl` -> "Approval required for api.sandboxes-cloud.docker.com:443"
    - a goversbx block, not sbx's). Requested and got it approved. After that the daemon log's
    `"policy fetch failed"` changed from an opaque "auth token rejected" at the network layer to a
    real `401 Unauthorized` from Docker's own API (confirmed with a direct authenticated `curl`) -
    i.e. the network path is now open, but Docker's governance/policy-snapshot API rejects this
    account's token for that specific endpoint even though plain Docker Hub/registry auth (image
    pulls, `sbx create`) works fine. Restarting the daemon and re-running `sbx login` (which itself
    warned `could not refresh sandbox policies in the running daemon`) didn't change the 401.
    `strings` also turned up a `v1/user_profiles/%s/enrollment_url?beta=true` + "token exchange"
    code path next to the governance error strings, suggesting Docker Sandboxes governance needs a
    separate account enrollment/entitlement step beyond a plain `sbx login` - plausibly one normally
    done through the Docker Desktop GUI, which this headless `apt install docker-sbx` build skips.
  - **Conclusion:** not an org-policy problem and not a goversbx/network problem (fixed that part -
    `api.sandboxes-cloud.docker.com` is now allowed for this sandbox). It's the `<docker-user>` Docker
    account not being authorized against Docker's Sandboxes governance API (`kit.allowedSources`,
    filesystem mount policy, and centrally-managed network policy all read through this one 401'ing
    endpoint) - plain sandbox creation, image pulls and `sbx exec` all work fine without it. KVM,
    nested virtualization, and sbx itself are all confirmed working. **Not fixable from inside the
    sandbox or via goversbx** (the one actual network block in this chain is already lifted).
    Options for whoever resumes this: (a) find out whether `<docker-user>` (or whichever account logs
    into the inner sbx) needs a separate Docker Sandboxes enrollment step done via a browser/Docker
    Desktop; (b) try a different already-enrolled Docker account for the inner `sbx login`; (c) treat
    the nested-sbx idea as validated only up to "can create real workspace-less sandboxes and pull
    real images", and keep testing goversbx's actual mechanics (kits, network policy, workspaces) on
    the host as before.

## What exists

One deployable, `daemon/` (Java 21 bytecode, Gradle 9.8.1 wrapper), plus `sandbox-kit/`
(packaging only). The daemon runs on the host, outside every sandbox, with two listeners:

| Port | Bind | Serves |
|------|------|--------|
| 8787 (`GOVERSBX_SANDBOX_API_PORT`) | `0.0.0.0` (`GOVERSBX_SANDBOX_API_BIND`) | MCP endpoint `/mcp` (Streamable HTTP) + `/api/health` - what sandboxes reach |
| 8788 (`GOVERSBX_ADMIN_PORT`) | `127.0.0.1` only | Admin web UI `/`, `GET /api/requests`, `POST /api/requests/{id}/approve\|deny`, `POST /api/sandboxes/{name}/register` |

Three bounded contexts under `run.fabian.daemon`, talking only through `*.api` packages:

- `networkaccess` - request lifecycle (in-memory), approve -> `sbx policy allow network <host> --sandbox <name>`.
- `mcp` - tools `request_network_access(host, reason, timeoutSeconds?)` (blocks up to 120 s for a
  decision) and `check_network_access_status(requestId)`.
- `sandboxidentity` - reactive sandbox identity: the sandbox always sends the literal header
  `X-Goversbx-Sandbox-Name: goversbx-sandbox-identity-placeholder-v1`; when the daemon sees it
  unsubstituted it runs `sbx ls --format json` and `sbx secret set-custom --sandbox <name> --host
  <host> --env GOVERSBX_SANDBOX_TOKEN --placeholder <literal> --value <name>` for every unregistered
  running sandbox matching `GOVERSBX_IDENTITY_SANDBOX_PATTERN` (default: all) and tells the agent
  to retry. From then on the sbx proxy rewrites the
  placeholder to the real sandbox name.

`sandbox-kit/`: sbx v2 mixin kits `kits/goversbx-{claude,pi,omp,opencode}/` (spec.yaml + files/),
each with a copy of the shared skill from `skill/goversbx-network-access/` (`syncKitSkills`; `check`
fails on drift). Details in `AGENTS.md`, "Sandbox kit".

### Verified

- 29 automated tests pass (`./gradlew :daemon:test`): domain, application service, admin API and
  registration endpoint via `javalin-testtools`, the MCP endpoint via the MCP Java SDK's own client,
  `sbx ls` JSON parsing against real output.
- Manual curl runs against the running daemon: full MCP Streamable HTTP handshake, header
  propagation into the admin view, reactive-registration retry message.
- pi script against real pi 1.2.0 (`pi mcp list` connects, header sent verbatim, skill discovered).
- sbx behavior from primary sources: `secret set-custom` substitutes placeholders in all outbound
  headers to `--host`, per sandbox, and applies to running sandboxes without restart
  (`docker/sbx-releases` release notes via `gh api`); `sbx ls --format json` shape (user-pasted).

### Never run for real yet

Everything that needs a real `sbx` host: `sbx policy allow`, `sbx secret set-custom`, `sbx ls` from
the daemon (all default to dry-run, `GOVERSBX_SBX_DRY_RUN=true`), proxy substitution of our header,
the network path from a sandbox to the daemon, Claude Code actually calling the tools.

## Manual MVP test runbook (Claude Code) - fallback for debugging the automated test

Goal: an agent in a sandbox asks for a blocked host, a human approves in the web UI, the host
becomes reachable from that sandbox.

**On the host**

1. Build and start the daemon for real (not dry-run), with the identity target set to the
   hostname sandboxes will use to reach it:
   ```bash
   ./gradlew :daemon:shadowJar
   GOVERSBX_SBX_DRY_RUN=false \
   GOVERSBX_IDENTITY_TARGET_HOST=host.docker.internal \
   java -jar daemon/build/libs/goversbx-daemon.jar
   ```
   `sbx` must be on `PATH` (else `GOVERSBX_SBX_BINARY`). If your `sbx` is older than v0.48.0, set
   `GOVERSBX_SBX_LS_FORMAT_ARGS=--json`.
2. Let sandboxes reach the daemon. Sandboxes reach host services as `host.docker.internal`, and
   the port must be allowed by network policy - the sandbox docs phrase this as allowing
   `localhost:<port>`, e.g. `sbx policy allow network localhost:8787` (exact form to confirm).
3. Open http://127.0.0.1:8788 for the admin UI.

**In a Claude Code sandbox**

4. Normally the kit does this (`sbx create --kit sandbox-kit/kits/goversbx-claude ...`). By hand:
   ```bash
   claude mcp add goversbx-network "http://host.docker.internal:8787/mcp" --transport http \
     --header "X-Goversbx-Sandbox-Name: goversbx-sandbox-identity-placeholder-v1" --scope user
   ```
   Copy `sandbox-kit/skill/goversbx-network-access/` to `~/.claude/skills/`. Start a new Claude
   session so the server and skill are loaded; `claude mcp list` should show it connected.
5. Ask Claude to fetch something from a host that is blocked, e.g. "lade https://httpbin.org/get".

**Expected**

6. First tool call: "identity isn't registered yet ... please retry". The daemon log should show
   `sbx ls` and `sbx secret set-custom` for the running sandboxes. Claude retries.
7. Second call: a pending request appears in the admin UI **with the real sandbox name** (not the
   placeholder). Approve it.
8. The daemon runs `sbx policy allow network <host> --sandbox <name>`; the UI shows the sbx output;
   `sbx policy ls` on the host shows the rule; Claude's retried fetch succeeds.

**If it goes wrong**

| Symptom | Likely cause / what to check |
|---------|------------------------------|
| `claude mcp list` shows the server failed | Sandbox can't reach `host.docker.internal:8787`: policy (step 2), daemon bind address, `curl -v http://host.docker.internal:8787/api/health` from the sandbox. |
| "please retry" on every call, never a pending request | Placeholder isn't being substituted: `--host` doesn't match the host the sandbox calls (must be `host.docker.internal` here), the request bypasses the sbx proxy, or `secret set-custom` failed (daemon log; `sbx secret ls`). To keep testing the rest of the flow, temporarily register the MCP server with the real sandbox name as header value. |
| `/mcp` shows goversbx-network "needs authentication" / "Dynamic Client Registration rejected (HTTP 404)" | Claude Code started while the sbx proxy still answered 403 (port not allowed yet) and cached the server as OAuth-protected. Allow the port, then delete the `goversbx-network` entry from `~/.claude/mcp-needs-auth-cache.json` and the `goversbx-network\|...` key under `mcpOAuth` in `~/.claude/.credentials.json`, and restart Claude. With the kit this doesn't happen - the allow-list exists before Claude starts. |
| Request shows sandbox `unknown-sandbox` | Header missing entirely - check the `--header` in `~/.claude.json`. |
| Approved but host still blocked | `sbx policy allow` output in the UI (`sbxApplied`/`sbxOutput`); check `sbx policy ls`. |

## Open questions

1. ~~Sandbox -> daemon network path.~~ **Resolved on a real host:** sandboxes reach the daemon at
   `http://host.docker.internal:8787` through the sbx proxy, after `sbx policy allow network
   localhost:8787 --sandbox <n>`; the proxy treats that traffic as `localhost`, so identity secrets
   use `--host localhost`. (`daemon.internal` from the original design never existed; kit defaults
   are now `host.docker.internal`.)
2. ~~Installing the kit into new sandboxes.~~ **Resolved:** v2 mixin kits (`sandbox-kit/kits/`,
   `sbx create|run --kit <dir|git|zip>` or `sbx kit add`), verified for Claude on the host. Known gap from the kit docs: `sbx kit add` of a mixin doesn't write its
   agent instructions (kits-memory) - harmless here, the skill carries the same guidance.
3. **Pending requests are in-memory** and lost on restart (an agent then gets "unknown requestId"
   from `check_network_access_status` and should ask again). Sandbox registrations are durable since
   2026-10-15 (`sandbox-registrations.json`).

## Backlog (after the Claude MVP works)

- Find where mixin agent instructions land; optionally a launchd agent so the daemon starts at login.
- Run `scripts/e2e-pi.sh`, `scripts/e2e-omp.sh`, `scripts/e2e-opencode.sh` for real against a real
  sbx host (see "pi, oh-my-pi, opencode" section above - mechanics-only so far).
- Out of MVP scope so far: revocation/expiry of approvals, persistence of pending requests (sandbox
  registrations are persisted; the admin UI is token-gated), audit log, deny reason back to the agent.
