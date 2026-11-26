# Epic 0009: Google Antigravity CLI (`agy`) as a goversbx agent

Status: implementing (2026-11-25, P1-P5 accepted as proposed). `register_agy` and the launcher
tests S1-S3 are green; **S5 green on the host** (2026-11-25, agent `antigravity`); S6 (real agy:
M3-M6) still open. Docs read 2026-11-25:
antigravity.google/docs/{mcp,skills,rules}. Note from the implementation: the trigger (`agy` on
PATH or `~/.gemini`) also fires in a Gemini-CLI-only sandbox - harmless (an unused entry and skill);
S6 runs agy with its skip-permissions flag, so M5 needs a separate run without it.

## Problem

goversbx registers its MCP endpoint, skill and "use goversbx" rule for Claude Code, opencode, pi
and oh-my-pi (`register-mcp.sh`). An `agy` sandbox gets the kit's network rules but no endpoint:
the agent never learns goversbx exists and falls back to asking the user for `sbx policy`.
The daemon itself is agent-agnostic (MCP over Streamable HTTP + the placeholder header), so the
work is in the kit - `AGENTS.md`: "adding an agent means adding a section to register-mcp.sh".

## What agy needs (from its docs, not measured)

| # | Fact | Source |
|---|---|---|
| A1 | Global MCP config `~/.gemini/config/mcp_config.json` (shared by the Antigravity app, CLI and IDE), `{"mcpServers": {name: {"serverUrl": ..., "headers": {...}, "timeoutSeconds": n}}}`; `url` also accepted, `httpUrl` and HTTP+SSE not; remote servers must speak Streamable HTTP (ours does). Workspace config `.agents/mcp_config.json` exists but lives in the user's checkout. | docs/mcp |
| A2 | A tool call may run 3 min by default; `timeoutSeconds` per server raises or disables it. | docs/mcp |
| A3 | **MCP tools run in Ask mode by default** - every call needs the user's OK in agy - unless the permission policy allows them: `mcp(server/*)` in `~/.gemini/antigravity-cli/settings.json` `permissions.allow`. The community sbx kit seeds `mcp(*)`; the official `sbx/antigravity` workload starts agy with a skip-permissions flag. | docs/mcp, shelajev/agy-sbx-kit, hub.docker.com/r/sbx/antigravity-kit |
| A4 | Tools load lazily by default (the agent reads the schema, then `call_mcp_tool`); `"eager": true` on a tool puts it into the model's tool list as `mcp_<server>_<tool>`. | docs/mcp |
| A5 | Global skills: `~/.gemini/config/skills/<name>/SKILL.md` (app, CLI and IDE); CLI-only `~/.gemini/antigravity-cli/skills/`. | docs/skills |
| A6 | Always-on global rules: `~/.gemini/GEMINI.md`, `~/.gemini/AGENTS.md`, `~/.gemini/config/{AGENTS,GEMINI}.md`; modular `~/.gemini/config/rules/*.md` (frontmatter required). | docs/rules |
| A7 | A fresh login left `~/.gemini/config/mcp_config.json` as an **empty (0-byte) file** (measured by a third party on agy 1.1.20) - "not valid JSON" by our current rule. | v1cferr/dotfiles notes |
| A8 | Docker publishes a v3 workload kit `sbx/antigravity` (agent `agy`); a community kit `shelajev/agy-sbx-kit` also exists as workload and mixin. | hub.docker.com, GitHub |

## Change (proposal)

`register-mcp.sh` gains `register_agy`, run when `agy` is on PATH or `~/.gemini` exists:

1. Merge `"goversbx-network": {"serverUrl": "$URL", "headers": {"X-Goversbx-Sandbox-Name":
   "$PLACEHOLDER"}, "timeoutSeconds": 150}` into `~/.gemini/config/mcp_config.json` `mcpServers`
   with `jq` (agy is a native binary, no Node guaranteed - same as opencode). An empty file counts
   as `{}` (A7); a non-empty invalid file is never overwritten (existing rule). `timeoutSeconds`
   150 covers the tools' 120 s maximum wait (A2).
2. Skill linked into `~/.gemini/config/skills` (A5), via `link_skill`.
3. Permission (P2): add `mcp(goversbx-network/*)` to `permissions.allow` in
   `~/.gemini/antigravity-cli/settings.json` if the file exists or agy is installed - so calling
   goversbx does not itself need an in-agent approval (the tools only ask the human on the host).
4. Rule (P3): the marker-wrapped "blocked network → use goversbx" block, like Claude's, in
   `~/.gemini/GEMINI.md` (A6) - only if M4 shows agy otherwise follows the sandbox's own
   "ask the user for sbx policy" guidance.
5. Kit description, README agent list, AGENTS.md "Sandbox kit" get agy; the skill names the tools
   without a prefix already (agy: `mcp_goversbx-network_<tool>` when eager, A4).

`goversbx run --agent agy|antigravity` needs no launcher change if sbx knows the agent name (M1);
`goversbx setup` writes whatever agent the user names.

### To measure (M1-M6, real sbx on the host)

Host run 2026-11-25: `./gradlew :daemon:e2eTest --tests 'run.fabian.daemon.e2e.AntigravityKitTest'`
green with the default agent name (user report; S5 only, no real agy session).

| # | Question | Result |
|---|---|---|
| M1 | The agent name sbx uses for the official workload (`antigravity`? `agy`?); does the goversbx v3 mixin compose with it? | **`antigravity`**; the mixin composes (S5 created the sandbox with the kit). |
| M2 | `jq` (and `git`) in that image? Where `agy` is on PATH for the install hook (user `agent`). | `jq` is there and the hook found agy or `~/.gemini` - S5 saw the merged entry, the skill and the permission rule. `git` not checked. |
| M3 | Does agy pick up the merged `mcp_config.json` entry, connect, and send the placeholder header as written? Does the identity get substituted? | The identity flow works for the kit's endpoint (S5: placeholder call → "registering it now", second call pending under the sandbox's name - through curl in the sandbox). **agy's own connection not measured** (needs S6). |
| M4 | Without the rule block: does agy, given a 403 from the proxy, call `request_network_access` on its own or tell the user to run `sbx policy`? (decides P3) | Not measured (S6). |
| M5 | Does `mcp(goversbx-network/*)` in `permissions.allow` suffice when agy runs without the skip flag? | Not measured (separate run without the flag). |
| M6 | Lazy loading (A4): does the agent find the tools from the skill text? (decides P4) | Not measured (S6). |

## Scenarios

| # | Scenario | Level |
|---|---|---|
| S1 | Fake home with `agy` on PATH, no config: `register-mcp.sh` writes `mcp_config.json` with exactly the goversbx entry (serverUrl, header, timeoutSeconds), links the skill into `~/.gemini/config/skills`, adds the permission; a rerun changes nothing | `launcher` |
| S2 | Existing `mcp_config.json` with other servers: kept, goversbx added; **0-byte file**: treated as `{}`; invalid JSON: untouched, the agy step fails loudly, other agents still registered | `launcher` |
| S3 | Existing `settings.json` with other allow rules: kept, the goversbx rule added once; no settings file and no agy: nothing created | `launcher` |
| S4 | (if P3) the GEMINI.md block written once, user content kept, replaced when its text changes | `launcher` |
| S5 | Real sbx: a sandbox from the official Antigravity workload with the goversbx kit has the entry, skill and permission; the placeholder call registers the sandbox and the second call is pending under its own name | `e2e` (new `AntigravityKitTest`, like `ClaudeKitTest`) |
| S6 | Real agy (`@Tag("agent")`, opt-in): asked to fetch a blocked host, it calls `request_network_access` itself | `e2e` |

## Proposals (for the user)

1. **P1 - global config only** (`~/.gemini/config/mcp_config.json`), never the workspace's
   `.agents/mcp_config.json` (that is the user's checkout and would leak into their repo).
2. **P2 - pre-allow the goversbx tools in agy's permission policy** (`mcp(goversbx-network/*)`):
   calling goversbx only asks the human on the host; an extra in-agent prompt adds nothing.
3. **P3 - the global rule block in `~/.gemini/GEMINI.md` only if M4 shows it is needed**
   (Claude needed it).
4. **P4 - lazy tools** unless M6 shows the agent does not find them.
5. **P5 - ship with 0.7.0** if the host measurements are done in time, else 0.7.1.
