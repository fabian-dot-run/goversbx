#!/bin/sh
# Install and startup hook of the goversbx kit (sandbox-kit/kits/goversbx/goversbx.yaml). Runs as
# the `agent` user. Idempotent: the startup run happens next to a live session, and again on every
# boot.
#
# Since 0.8.0 the goversbx tools reach an agent through the sandbox's own MCP gateway (the
# `mcp-gateway` server sbx gives its agents): the daemon registers `goversbx-<sandbox>` with sbx on
# the host and loads it into this sandbox, so the sandbox's identity never passes through the
# sandbox (docs/specs/0006-mcp-via-sbx-gateway). This script therefore registers NO goversbx
# endpoint any more. For every agent it finds it
#   - removes the `goversbx-network` entry an earlier version wrote into that agent's config (that
#     entry only; it pointed at the daemon, which sandboxes can no longer reach),
#   - makes sure the goversbx-network-access skill is where that agent looks for skills,
#   - for Claude Code: keeps the "use goversbx for blocked hosts" rule in ~/.claude/CLAUDE.md,
#   - for the agents sbx does not wire its gateway into (pi, oh-my-pi, Antigravity `agy`): adds an
#     `mcp-gateway` entry pointing at $MCP_GATEWAY_URL, unless the agent has one. sbx does that
#     itself for claude, codex, copilot, cursor, devin, docker-agent, droid, kiro, opencode, shell.
#
# Also sets a git credential helper for the GitLab instance (GOVERSBX_GITLAB_URL, kit arg
# gitlabUrl), so plain https git URLs work once the sandbox holds a credential from goversbx.
#
# An agent that is not installed is skipped silently, so is git. A config file that exists but is
# not valid JSON is never overwritten: that agent's step fails, the others still run, and the
# script exits 1 (an empty agy mcp_config.json counts as {} - a fresh agy login leaves one).
OLD_ENTRY="goversbx-network"
GATEWAY_ENTRY="mcp-gateway"
SKILL_NAME="goversbx-network-access"
GITLAB_URL="${GOVERSBX_GITLAB_URL:-https://gitlab.com}"
# MUST match the daemon's GitLab placeholder (the value sbx's proxy swaps for the minted token).
GITLAB_PLACEHOLDER="goversbx-gitlab-token-placeholder-v1"
SKILL_SRC="/usr/share/goversbx/skills/$SKILL_NAME"
# Outside the kit (`goversbx upgrade --exec` copies this directory into a sandbox sbx cannot add a
# kit to) the skill lies next to this script.
[ -d "$SKILL_SRC" ] || SKILL_SRC="$(cd "$(dirname "$0")" 2>/dev/null && pwd)/skills/$SKILL_NAME"
export PATH="$HOME/.local/bin:$HOME/.claude/local:$HOME/.bun/bin:$PATH"

failed=""
say() { echo "goversbx: $*"; }
has() { command -v "$1" >/dev/null 2>&1; }

# The sandbox's MCP gateway, as sbx hands it to every sandbox. The gateway takes a fixed sentinel
# as bearer token (the proxy manages the real one). Both values end up inside JSON written by this
# script, so anything but a plain URL / a plain word is not used. The sentinel must stay a literal
# no agent interpolates (pi and omp expand `${VAR}` and run `!command` in header values).
GATEWAY_URL="${MCP_GATEWAY_URL:-}"
if [ -n "$GATEWAY_URL" ] && ! printf '%s' "$GATEWAY_URL" | grep -Eq '^https?://[A-Za-z0-9._:/-]+$'; then
  say "MCP_GATEWAY_URL is not a plain http(s) URL, not registering it: $GATEWAY_URL"
  GATEWAY_URL=""
fi
SENTINEL="${MCP_SENTINEL_TOKEN_NAME:-proxy-managed}"
printf '%s' "$SENTINEL" | grep -Eq '^[A-Za-z0-9._-]+$' || SENTINEL="proxy-managed"
GATEWAY_AUTH="Bearer $SENTINEL"

# Links the bundled skill into a skills directory unless something is already there - the runtime
# exposes it itself wherever the workload declares a skills directory (agent-skill@1).
link_skill() { # $1 = skills directory
  [ -d "$SKILL_SRC" ] || return 0
  [ -e "$1/$SKILL_NAME" ] && return 0
  # Without a mixin kit sbx mounts the host's shared skills store read-only right at the agent's
  # skills directory (seen with claude on sbx 0.53): nothing can be linked there. The tools'
  # descriptions carry the agent without the skill.
  if ! mkdir -p "$1" 2>/dev/null || ! ln -s "$SKILL_SRC" "$1/$SKILL_NAME" 2>/dev/null; then
    say "skill not linked: $1 is not writable (the MCP tools work without it)"
  fi
  return 0
}

mentions() { # $1 = file, $2 = fixed text: the file exists and contains it
  [ -f "$1" ] && grep -q -F -- "$2" "$1"
}

# Brings one JSON config up to date with whatever JS runtime is there (pi is a Node app, omp a Bun
# app): the old goversbx-network entry goes, the gateway entry is added unless there is one. The
# file is written only when something changed, and not created when there is nothing to add.
# $1 = file, $2 = top-level key, $3 = gateway entry as JSON ("" = add none), $4 = JSON for a missing file.
update_json_js() {
  empty="${4:-}"
  [ -n "$empty" ] || empty='{}'
  GOVERSBX_FILE="$1" GOVERSBX_KEY="$2" GOVERSBX_ENTRY="$3" GOVERSBX_EMPTY="$empty" \
  GOVERSBX_OLD="$OLD_ENTRY" GOVERSBX_GATEWAY="$GATEWAY_ENTRY" "$JS_RUNTIME" -e '
const fs = require("fs");
const file = process.env.GOVERSBX_FILE;
const entry = process.env.GOVERSBX_ENTRY;
const exists = fs.existsSync(file);
if (!exists && !entry) process.exit(0);
const text = exists ? fs.readFileSync(file, "utf8") : "";
const config = JSON.parse(text.trim() ? text : process.env.GOVERSBX_EMPTY);
const key = process.env.GOVERSBX_KEY;
let changed = false;
const servers = config[key];
if (servers && Object.prototype.hasOwnProperty.call(servers, process.env.GOVERSBX_OLD)) {
  delete servers[process.env.GOVERSBX_OLD];
  changed = true;
}
if (entry && !(config[key] && config[key][process.env.GOVERSBX_GATEWAY])) {
  config[key] = config[key] || {};
  config[key][process.env.GOVERSBX_GATEWAY] = JSON.parse(entry);
  changed = true;
}
if (changed) {
  fs.mkdirSync(require("path").dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(config, null, 2) + "\n");
}
'
}

JS_RUNTIME=""
if has node; then JS_RUNTIME=node; elif has bun; then JS_RUNTIME=bun; fi

# Applies a jq filter to a JSON file and writes jq's output back only when it differs (`cat >`
# keeps owner and mode). A missing or blank file counts as {} - a fresh agy login leaves a 0-byte
# mcp_config.json; a file jq cannot take is never overwritten. $1 = file, $2 = filter, rest = jq args.
jq_update() {
  f="$1"; filter="$2"; shift 2
  tmp="$(mktemp)" || return 1
  if [ -f "$f" ] && grep -q '[^[:space:]]' "$f"; then
    jq "$@" "$filter" "$f" > "$tmp"
  else
    printf '{}' | jq "$@" "$filter" > "$tmp"
  fi || { rm -f "$tmp"; say "$f is not valid JSON (or not of the expected shape), not overwriting"; return 1; }
  rc=0
  cmp -s "$tmp" "$f" || { mkdir -p "$(dirname "$f")" && cat "$tmp" > "$f"; } || rc=1
  rm -f "$tmp"; return $rc
}

# --- Claude Code -----------------------------------------------------------------------------
# The rule for Claude's user memory. Its own function, not a here-document inside $(...): bash 3.2
# (the `sh` of macOS, where the launcher tests run this script) cannot parse an apostrophe in one.
claude_rule() {
  cat <<'GOVERSBX'
<!-- goversbx:start -->
## Blocked network access in this sandbox: use goversbx

This sandbox has the goversbx kit. When the sandbox proxy blocks a request - HTTP 403 with
"Approval required for <host>" or "Blocked by network policy ... no matching allow rule" - or
you need a host that is probably not allowed yet, do NOT ask the user to run
`sbx policy approval ...` or `sbx policy allow ...` themselves. Call the `request_network_access`
tool instead (skill: `goversbx-network-access`): it asks the human on the host, waits for the
decision and applies it, then retry. The goversbx tools come through the sandbox's `mcp-gateway`
MCP server. If you see `goversbx_setup` but not `request_network_access`, call `goversbx_setup`
once - the other tools appear a moment later. For this case this supersedes the "When a request
is blocked" guidance in the sandbox's CLAUDE.md; fall back to that guidance only if the tools
are unavailable, or for "Blocked by org policy" / "Blocked by local rule", which goversbx
cannot lift.
<!-- goversbx:end -->
GOVERSBX
}

# sbx wires `mcp-gateway` into Claude Code itself; only the old direct entry has to go.
setup_claude() {
  if mentions "${CLAUDE_CONFIG_DIR:-$HOME}/.claude.json" "\"$OLD_ENTRY\""; then
    claude mcp remove "$OLD_ENTRY" --scope user >/dev/null 2>&1 || true
  fi
  link_skill "$HOME/.claude/skills"
  # Always-loaded rule in Claude's user memory. Needed because the sandbox's own CLAUDE.md says
  # "Approval required -> ask the user to run sbx policy approval", while a kit's agent context is
  # only a pointer under "## Kits" (also with agent-context@2, sbx 0.51.0) and a skill only loads
  # when Claude picks it - observed on a real host: Claude followed the sbx text until told "use
  # goversbx". The block is wrapped in markers and written once per content, so a user's own
  # CLAUDE.md content is kept and a rerun changes nothing.
  f="$HOME/.claude/CLAUDE.md"
  mkdir -p "$HOME/.claude" && touch "$f" || return 1
  block="$(claude_rule)"
  current="$(sed -n '/<!-- goversbx:start -->/,/<!-- goversbx:end -->/p' "$f")"
  if [ "$current" != "$block" ]; then
    # No `sed -i`: GNU and BSD sed disagree about it. `cat >` keeps the file's owner and mode.
    tmp="$(mktemp)" || return 1
    sed '/<!-- goversbx:start -->/,/<!-- goversbx:end -->/d' "$f" > "$tmp" \
      && printf '%s\n' "$block" >> "$tmp" && cat "$tmp" > "$f"
    rc=$?; rm -f "$tmp"; return $rc
  fi
}

# --- opencode --------------------------------------------------------------------------------
# Global config ~/.config/opencode/opencode.json, "mcp": { name: {...} }; skills in
# ~/.agents/skills. sbx wires the gateway into opencode itself. opencode is a standalone binary, so
# the old entry is removed with jq - which is only needed when there is one.
setup_opencode() {
  cfg="${OPENCODE_CONFIG:-$HOME/.config/opencode/opencode.json}"
  link_skill "$HOME/.agents/skills"
  mentions "$cfg" "\"$OLD_ENTRY\"" || return 0
  has jq || { say "jq not found - cannot remove the old $OLD_ENTRY entry from $cfg"; return 1; }
  jq_update "$cfg" 'if (.mcp | type) == "object" then del(.mcp[$old]) else . end' --arg old "$OLD_ENTRY"
}

# --- pi (earendil-works/pi >= 1.0) -----------------------------------------------------------
# User-level ~/.pi/agent/mcp.json (a project's .pi/mcp.json is only read once trusted).
# "exposure": "direct" declares the tools like built-ins; pi's default would hide them in codemode.
# pi and omp merges run with node, else bun; with neither only the skill is linked.
setup_pi() {
  link_skill "$HOME/.agents/skills"
  [ -n "$JS_RUNTIME" ] || return 0
  entry=""
  [ -z "$GATEWAY_URL" ] || entry="{\"url\":\"$GATEWAY_URL\",\"headers\":{\"Authorization\":\"$GATEWAY_AUTH\"},\"exposure\":\"direct\",\"description\":\"The sandbox's MCP gateway (goversbx: human-approved network access and credentials)\"}"
  update_json_js "${PI_MCP_CONFIG:-$HOME/.pi/agent/mcp.json}" mcpServers "$entry"
}

# --- oh-my-pi (omp) --------------------------------------------------------------------------
# <agentDir>/mcp.json and <agentDir>/skills; <agentDir> is profile-scoped (OMP_PROFILE/PI_PROFILE),
# PI_CODING_AGENT_DIR overrides the default profile's directory, OMP_AGENT_DIR overrides all.
setup_omp() {
  profile="${OMP_PROFILE:-${PI_PROFILE:-}}"
  if [ -n "${OMP_AGENT_DIR:-}" ]; then agent_dir="$OMP_AGENT_DIR"
  elif [ -n "$profile" ]; then agent_dir="$HOME/.omp/profiles/$profile/agent"
  else agent_dir="${PI_CODING_AGENT_DIR:-$HOME/.omp/agent}"; fi
  link_skill "$agent_dir/skills"
  [ -n "$JS_RUNTIME" ] || return 0
  entry=""
  [ -z "$GATEWAY_URL" ] || entry="{\"type\":\"http\",\"url\":\"$GATEWAY_URL\",\"headers\":{\"Authorization\":\"$GATEWAY_AUTH\"}}"
  update_json_js "$agent_dir/mcp.json" mcpServers "$entry" \
    '{"$schema":"https://raw.githubusercontent.com/can1357/oh-my-pi/main/packages/coding-agent/src/config/mcp-schema.json"}'
}

# --- Google Antigravity CLI (agy) -------------------------------------------------------------
# Global ~/.gemini/config/mcp_config.json, "mcpServers": { name: { serverUrl, headers, timeoutSeconds } },
# shared by the Antigravity app, CLI and IDE (the workspace's .agents/mcp_config.json is the user's
# checkout and stays untouched); skills in ~/.gemini/config/skills. MCP tools run in Ask mode unless
# permissions.allow in ~/.gemini/antigravity-cli/settings.json allows them, so the goversbx tools -
# those only, by name, not everything the gateway serves - are pre-allowed there: calling them only
# asks the human on the host. agy is a native binary, so the merges use jq
# (docs/specs/0009-antigravity-agent/epic.md).
setup_agy() {
  cfg="${AGY_MCP_CONFIG:-$HOME/.gemini/config/mcp_config.json}"
  settings="${AGY_SETTINGS:-$HOME/.gemini/antigravity-cli/settings.json}"
  old_rule="mcp($OLD_ENTRY/*)"
  link_skill "$HOME/.gemini/config/skills"
  has_old=""; mentions "$cfg" "\"$OLD_ENTRY\"" && has_old=1
  has_old_rule=""; mentions "$settings" "$old_rule" && has_old_rule=1
  [ -n "$GATEWAY_URL$has_old$has_old_rule" ] || return 0
  has jq || { say "jq not found - cannot update $cfg"; return 1; }
  if [ -n "$GATEWAY_URL$has_old" ]; then
    # timeoutSeconds 150 covers the tools' 120 s maximum wait (agy's default limit is 3 min).
    jq_update "$cfg" 'if (.mcpServers | type) == "object" then del(.mcpServers[$old]) else . end
        | if $url != "" and .mcpServers[$gateway] == null
          then .mcpServers[$gateway] = { "serverUrl": $url, "headers": { "Authorization": $auth }, "timeoutSeconds": 150 }
          else . end' \
      --arg old "$OLD_ENTRY" --arg gateway "$GATEWAY_ENTRY" --arg url "$GATEWAY_URL" --arg auth "$GATEWAY_AUTH" || return 1
  fi
  # The settings file is created (mode 600, like agy's own) only where agy is installed.
  if [ ! -f "$settings" ]; then
    { has agy && [ -n "$GATEWAY_URL" ]; } || return 0
    mkdir -p "$(dirname "$settings")" && (umask 077 && : > "$settings") || return 1
  fi
  [ -n "$GATEWAY_URL$has_old_rule" ] || return 0
  rules='[]'
  [ -z "$GATEWAY_URL" ] || rules="$(printf '%s\n' goversbx_setup request_network_access check_network_access_status \
      list_credential_permissions request_credential check_credential_status list_credentials \
    | jq -R --arg gateway "$GATEWAY_ENTRY" '"mcp(" + $gateway + "/" + . + ")"' | jq -s -c .)" || return 1
  jq_update "$settings" '.permissions.allow = ((.permissions.allow // []) | map(select(. != $old)) | . + ($rules - .))' \
    --arg old "$old_rule" --argjson rules "$rules"
}

run() { # $1 = agent label, $2 = function
  if "$2"; then say "set up for $1"; else say "could not set up $1"; failed="$failed $1"; fi
}

# --- git --------------------------------------------------------------------------------------
# git asks the helper only after a 401, so anonymous access to public projects stays anonymous.
# git builds the Basic header from oauth2:<placeholder> and the sbx proxy substitutes inside it.
# The helper answers `get` only and ignores `store`/`erase` (there is nothing to store: the token
# never enters the sandbox). Set once with --global; a helper for exactly this URL in any scope
# (the user's, or one sbx brings) is never touched (docs/specs/0004-credential-requests/slice-2.md,
# P1/P3). Read from / so a repository's local config does not count.
set_git_helper() {
  printf '%s' "$GITLAB_URL" | grep -Eq '^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~-]+)*$' \
    || { say "GOVERSBX_GITLAB_URL is not an https://host[:port][/path] URL: $GITLAB_URL"; return 1; }
  key="credential.$GITLAB_URL.helper"
  (cd / && git config --get-all "$key") >/dev/null 2>&1 && return 0
  git config --global "$key" \
    "!f() { test \"\$1\" != get || printf \"username=oauth2\\npassword=$GITLAB_PLACEHOLDER\\n\"; }; f" || return 1
  say "git credential helper set for $GITLAB_URL (plain https git URLs use the goversbx credential)"
}

if has git; then set_git_helper || { say "could not set the git credential helper"; failed="$failed git"; }; fi

has claude && run "Claude Code" setup_claude
{ has opencode || [ -d "$HOME/.config/opencode" ]; } && run opencode setup_opencode
{ has pi || [ -d "$HOME/.pi" ]; } && run pi setup_pi
{ has omp || [ -d "$HOME/.omp" ]; } && run oh-my-pi setup_omp
{ has agy || [ -d "$HOME/.gemini" ]; } && run agy setup_agy

[ -z "$failed" ] || { say "failed for:$failed"; exit 1; }
exit 0
