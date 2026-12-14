#!/usr/bin/env bash
# End-to-end test of the goversbx MVP against a real sbx host, using a throwaway `shell` sandbox
# with the pi coding agent (earendil-works/pi) installed into it - sbx has no built-in pi agent.
# Run this ON THE HOST (where `sbx` works), from anywhere inside the repo:
#
#   scripts/e2e-pi.sh
#
# What it does, each step printed as PASS/FAIL:
#   1. builds the daemon and starts it for real (GOVERSBX_SBX_DRY_RUN=false)
#   0. validates the pi kit (`sbx kit validate sandbox-kit/kits/goversbx`)
#   2. creates two throwaway `shell` sandboxes WITH the kit, installs pi into each via npm
#   3. checks that the kit's network allow-list lets the sandbox reach the daemon (falls back to an
#      explicit `sbx policy allow network localhost:<port> --sandbox ...` and reports a FAIL if not)
#   4. agent side via curl inside the sandbox (same path pi takes: through the sbx proxy, with the
#      placeholder header): first call -> "please retry" + reactive registration, second call ->
#      pending request that must carry the REAL sandbox name -> approved by this script via the
#      admin API -> the daemon's `sbx policy allow` must have worked -> the host becomes reachable
#   5. checks what the kit installed (`pi mcp list`, skill), then asks real pi (`pi --print`) to
#      curl a second blocked host WITHOUT mentioning goversbx - it must request access on its own.
#      Needs ANTHROPIC_API_KEY (or another provider key pi accepts); skipped if unset.
#   6. removes the sandbox and stops the daemon
#
# Needs on the host: sbx, java (21+), curl, jq. bash 3.2 compatible (macOS).
#
# Knobs (env vars):
#   TARGET_HOST=example.org       host the curl-driven agent asks for (must be blocked beforehand)
#   PI_TARGET_HOST=example.net    host pi asks for (must be blocked beforehand)
#   PI_PACKAGE=@earendil-works/pi-coding-agent   npm package installed into the sandbox
#   SKIP_PI=1                     skip step 5 (also auto-skipped if ANTHROPIC_API_KEY is unset)
#   KEEP_SANDBOX=1                don't remove the sandbox at the end (for debugging)
#   SANDBOX_NAME=...              name for the throwaway sandbox (default goversbx-e2e-pi-<timestamp>)
#   GOVERSBX_SANDBOX_API_PORT/GOVERSBX_ADMIN_PORT   daemon ports (default 8787/8788)
#   SBX=sbx                       sbx binary
#   SANDBOX_DAEMON_HOST=host.docker.internal   how the sandbox reaches the host
#   IDENTITY_TARGET_HOST=localhost             set-custom --host (how the proxy sees that host)
#   PI_TIMEOUT=300                 seconds to wait for `pi --print`
#
# `registry.npmjs.org` must be reachable from the sandbox to install pi - allow it beforehand if the
# host's sbx policy doesn't already (docs/plan.md: "installed into a scratch prefix once
# registry.npmjs.org was approved"). Mechanics only verified so far (docs/plan.md "Verified against
# real pi"): pi's own `--print`/`-p` one-shot flag, MCP tool visibility (`exposure: "direct"` is
# declared to the model regardless of `--tools`), and `ANTHROPIC_API_KEY` as the credential env var
# are all sourced from pi's docs (packages/coding-agent/docs/{cli,mcp,environment-variables}.md) but
# an actual autonomous tool call (this script's step 5) was never run for real - that's what this
# script is for.

#
# NOT RERUN SINCE 0.8.0 (spec 0006, identity through the sbx MCP gateway). Only what the kit and the
# launcher no longer have was adapted, mechanically: no `daemonPort` kit arg (the sandboxes are
# created with `--static-mcp none` instead - goversbx serves static sandboxes only), and the checks
# of what the kit wrote now expect NO `goversbx-network` entry in the agent. Steps 3, 4 and 4b still
# call the daemon directly from inside the sandbox with the identity placeholder - the 0.7.0 path:
# the 0.8.0 daemon listens on 127.0.0.1 and no longer knows the placeholder, so they fail until this
# script is rewritten to go through the gateway. The e2e suite proper is `./gradlew :daemon:e2eTest`.

set -u

SBX="${SBX:-sbx}"
TARGET_HOST="${TARGET_HOST:-example.org}"
PI_TARGET_HOST="${PI_TARGET_HOST:-example.net}"
PI_PACKAGE="${PI_PACKAGE:-@earendil-works/pi-coding-agent}"
SANDBOX_NAME="${SANDBOX_NAME:-goversbx-e2e-pi-$(date +%Y%m%d%H%M%S)}"
SANDBOX_API_PORT="${GOVERSBX_SANDBOX_API_PORT:-8787}"
ADMIN_PORT="${GOVERSBX_ADMIN_PORT:-8788}"
SANDBOX_DAEMON_HOST="${SANDBOX_DAEMON_HOST:-host.docker.internal}"
# The sbx proxy sees sandbox traffic to host.docker.internal as "localhost"; only `set-custom --host
# localhost` is substituted there (measured on sbx v0.48.0).
IDENTITY_TARGET_HOST="${IDENTITY_TARGET_HOST:-localhost}"
PI_TIMEOUT="${PI_TIMEOUT:-300}"
PLACEHOLDER="goversbx-sandbox-identity-placeholder-v1"

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
KIT_DIR="$REPO_DIR/sandbox-kit/kits/goversbx"
# The kit has no daemon args any more (0.8.0). goversbx serves static-MCP sandboxes only, and a
# plain `sbx create` gives a dynamic one.
KIT_ARGS="--static-mcp none"
RUN_DIR="$HOME/.cache/goversbx-e2e/$SANDBOX_NAME"
WORKSPACE="$RUN_DIR/workspace"
DAEMON_LOG="$RUN_DIR/daemon.log"
ADMIN="http://127.0.0.1:$ADMIN_PORT"
# The admin API is token-gated (threat-model F3). The daemon of this run gets a token of its own,
# its own state dir (so the real ~/.local/state/goversbx is not touched) and never opens a browser.
ADMIN_TOKEN="e2e-admin-token-$$"
DAEMON_URL_FROM_SANDBOX="http://$SANDBOX_DAEMON_HOST:$SANDBOX_API_PORT"

SANDBOX_B="$SANDBOX_NAME-b"   # second throwaway sandbox, only to check identities stay per sandbox
IDENTITY_HOST_B="goversbx-e2e-identity-check.invalid"   # never contacted; its request gets denied

DAEMON_PID=""
CREATED_SANDBOXES=""
FAILURES=0

c_green=$'\033[32m'; c_red=$'\033[31m'; c_dim=$'\033[2m'; c_off=$'\033[0m'
[ -t 1 ] || { c_green=""; c_red=""; c_dim=""; c_off=""; }

step() { printf '\n== %s\n' "$*"; }
pass() { printf '%sPASS%s %s\n' "$c_green" "$c_off" "$*"; }
fail() { printf '%sFAIL%s %s\n' "$c_red" "$c_off" "$*"; FAILURES=$((FAILURES + 1)); }
info() { printf '%s     %s%s\n' "$c_dim" "$*" "$c_off"; }
die()  { fail "$*"; exit 1; }

cleanup() {
  step "Cleanup"
  if [ -n "$DAEMON_PID" ] && kill -0 "$DAEMON_PID" 2>/dev/null; then
    kill "$DAEMON_PID" 2>/dev/null; wait "$DAEMON_PID" 2>/dev/null
    info "daemon stopped (log: $DAEMON_LOG)"
  fi
  for sb in $CREATED_SANDBOXES; do
    if [ "${KEEP_SANDBOX:-0}" = 1 ]; then
      info "KEEP_SANDBOX=1 - sandbox $sb kept; remove with: $SBX rm --force $sb"
      continue
    fi
    "$SBX" secret rm --sandbox "$sb" --placeholder "$PLACEHOLDER" --force >/dev/null 2>&1
    "$SBX" rm --force "$sb" >/dev/null 2>&1 && info "sandbox $sb removed" \
      || info "could not remove $sb - remove manually: $SBX rm --force $sb"
  done
  echo
  if [ "$FAILURES" -eq 0 ]; then
    printf '%sE2E PASSED%s\n' "$c_green" "$c_off"
  else
    printf '%sE2E FAILED (%d failure(s))%s - daemon log kept at %s\n' "$c_red" "$FAILURES" "$c_off" "$DAEMON_LOG"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

in_sandbox() {
  "$SBX" exec \
    -e "DAEMON_URL=$DAEMON_URL_FROM_SANDBOX" \
    -e "PLACEHOLDER=$PLACEHOLDER" \
    -e "WORKSPACE=$WORKSPACE" \
    "$SANDBOX_NAME" sh -c "$1"
}

sandbox_status_of() {
  in_sandbox "curl -sS -o /dev/null -w '%{http_code}' --max-time 20 https://$1 2>/dev/null || true"
}

pending_request_json() { # $1 = host
  curl -sS -H "Authorization: Bearer $ADMIN_TOKEN" "$ADMIN/api/requests?status=pending" \
    | jq -c --arg h "$1" '[.[] | select(.host == $h)] | first // empty'
}

wait_for_pending() { # $1 = host, $2 = seconds; prints the request JSON
  local deadline=$(( $(date +%s) + $2 )) r
  while [ "$(date +%s)" -lt "$deadline" ]; do
    r="$(pending_request_json "$1")"
    [ -n "$r" ] && { echo "$r"; return 0; }
    sleep 2
  done
  return 1
}

approve() { # $1 = request id; prints the decided request JSON
  curl -sS -H "Authorization: Bearer $ADMIN_TOKEN" -X POST "$ADMIN/api/requests/$1/approve" \
    -H 'Content-Type: application/json' -d '{"decidedBy":"e2e-pi.sh"}'
}

check_approval() { # $1 = approve response JSON, $2 = host, $3 = label
  local applied out
  applied="$(echo "$1" | jq -r '.sbxApplied')"
  out="$(echo "$1" | jq -r '.sbxOutput')"
  if [ "$(echo "$1" | jq -r '.status')" = APPROVED ] && [ "$applied" = true ]; then
    pass "$3: approved, daemon ran sbx policy allow (output: ${out:-<empty>})"
  else
    fail "$3: approval did not apply the policy (sbxApplied=$applied, output: $out)"
  fi
  if "$SBX" policy ls "$SANDBOX_NAME" --format json 2>/dev/null | grep -q -F "$2"; then
    pass "$3: sbx policy ls $SANDBOX_NAME --format json lists $2"
  else
    info "$3: could not confirm $2 via sbx policy ls (summary output only) - the reachability check decides"
  fi
}

# ---------------------------------------------------------------------------------------------
step "Preflight"
for tool in "$SBX" java curl jq; do
  command -v "$tool" >/dev/null 2>&1 || die "'$tool' not found on PATH"
done
for port in "$SANDBOX_API_PORT" "$ADMIN_PORT"; do
  curl -s -o /dev/null --max-time 2 "http://127.0.0.1:$port/" && die "port $port is already in use - stop the running daemon first"
done
pass "sbx, java, curl, jq present; ports $SANDBOX_API_PORT/$ADMIN_PORT free"
info "sandbox: $SANDBOX_NAME, run dir: $RUN_DIR"
if out="$("$SBX" kit validate "$KIT_DIR" 2>&1)"; then
  pass "sbx kit validate $KIT_DIR"
  [ -n "$out" ] && info "$out"
else
  echo "$out"; die "sbx kit validate $KIT_DIR failed"
fi

# ---------------------------------------------------------------------------------------------
step "1. Build and start the daemon (real sbx calls)"
mkdir -p "$WORKSPACE"
(cd "$REPO_DIR" && ./gradlew -q :daemon:shadowJar) >"$RUN_DIR/build.log" 2>&1 \
  || { cat "$RUN_DIR/build.log"; die "daemon build failed"; }
GOVERSBX_SBX_DRY_RUN=false \
GOVERSBX_SBX_BINARY="$SBX" \
GOVERSBX_IDENTITY_TARGET_HOST="$IDENTITY_TARGET_HOST" \
GOVERSBX_IDENTITY_SANDBOX_PATTERN="$SANDBOX_NAME(-b)?" \
GOVERSBX_SANDBOX_API_PORT="$SANDBOX_API_PORT" \
GOVERSBX_ADMIN_PORT="$ADMIN_PORT" \
GOVERSBX_ADMIN_TOKEN="$ADMIN_TOKEN" \
GOVERSBX_STATE_DIR="$RUN_DIR/state" \
GOVERSBX_AUTO_OPEN_DASHBOARD=false \
  java -jar "$REPO_DIR/daemon/build/libs/goversbx-daemon.jar" >"$DAEMON_LOG" 2>&1 &
DAEMON_PID=$!
for _ in $(seq 1 30); do
  curl -s -o /dev/null "$ADMIN/api/health" && break
  sleep 1
done
curl -s -o /dev/null "$ADMIN/api/health" || { tail -30 "$DAEMON_LOG"; die "daemon did not come up"; }
pass "daemon running (pid $DAEMON_PID), admin UI $ADMIN"
info "sandbox identity registration limited to $SANDBOX_NAME and $SANDBOX_B - other sandboxes are not touched"

# ---------------------------------------------------------------------------------------------
step "2. Create throwaway shell sandboxes with the pi kit, install pi"
# shellcheck disable=SC2086 # KIT_ARGS is deliberately word-split
if out="$("$SBX" create --kit "$KIT_DIR" $KIT_ARGS --name "$SANDBOX_NAME" shell "$WORKSPACE" 2>&1)"; then
  CREATED_SANDBOXES="$SANDBOX_NAME"
  pass "sbx create --kit $KIT_DIR $KIT_ARGS --name $SANDBOX_NAME shell $WORKSPACE"
  echo "$out" | grep -i -E "warn|kit" | while IFS= read -r l; do info "$l"; done
else
  echo "$out"; die "sbx create failed"
fi
# shellcheck disable=SC2086
if out="$("$SBX" create --kit "$KIT_DIR" $KIT_ARGS --name "$SANDBOX_B" shell 2>&1)"; then
  CREATED_SANDBOXES="$CREATED_SANDBOXES $SANDBOX_B"
  pass "sbx create --kit ... --name $SANDBOX_B shell (second sandbox, for the identity-isolation check)"
else
  fail "sbx create --name $SANDBOX_B shell failed - identity-isolation check will be skipped: $out"
fi
status="$("$SBX" ls --format json 2>/dev/null | jq -r --arg n "$SANDBOX_NAME" '.[] | select(.name == $n) | .status')"
info "sandbox status after create: ${status:-unknown}"
if out="$(in_sandbox 'echo ok' 2>&1)" && [ "$(echo "$out" | tail -1)" = ok ]; then
  pass "sbx exec works"
else
  echo "$out"; die "sbx exec $SANDBOX_NAME failed (sandbox not running? try: $SBX run --name $SANDBOX_NAME)"
fi
# pi is a Node app and the kit's MCP merge needs a JS runtime too. The shell workload is a published
# Debian kit since sbx 0.51 and no longer ships node, so this script installs the current Node 22
# from nodejs.org into ~/.local when it is missing (~/.local/bin is on the kit script's PATH and on
# a login shell's). Installing node and pi is this script's job, not the kit's.
INSTALL_NODE='set -e
export PATH="$HOME/.local/bin:$PATH"
if command -v node >/dev/null 2>&1; then echo "node $(node --version) already there"; exit 0; fi
case "$(uname -m)" in aarch64|arm64) arch=arm64 ;; x86_64|amd64) arch=x64 ;; *) echo "unsupported architecture $(uname -m)"; exit 1 ;; esac
base=https://nodejs.org/dist/latest-v22.x
file="$(curl -fsSL "$base/SHASUMS256.txt" | grep -o "node-v[0-9.]*-linux-$arch\.tar\.gz" | head -n 1)"
[ -n "$file" ] || { echo "no linux-$arch tarball listed at $base"; exit 1; }
mkdir -p "$HOME/.local"
curl -fsSL "$base/$file" | tar -xz -C "$HOME/.local" --strip-components=1
echo "node $("$HOME/.local/bin/node" --version) installed from $file"'
# The pi kit's permissions.network.allow only covers the daemon host, not general internet access -
# whatever the sandbox's default sbx policy doesn't already allow (e.g. a fresh deny-all/balanced
# host) has to be granted explicitly here, same fallback pattern as step 3's daemon-reachability
# check (docs/plan.md: a prior real run needed registry.npmjs.org approved for this to work).
for sb in $CREATED_SANDBOXES; do
  "$SBX" policy allow network "registry.npmjs.org:443" --sandbox "$sb" >/dev/null 2>&1
  "$SBX" policy allow network "nodejs.org:443" --sandbox "$sb" >/dev/null 2>&1
  if out="$("$SBX" exec "$sb" sh -c "$INSTALL_NODE" 2>&1)"; then
    pass "$(echo "$out" | tail -n 1) in $sb"
  else
    echo "$out"; die "installing node failed in $sb - nodejs.org is allowed for $sb; if the download redirects elsewhere: sbx policy allow network <host>:443 --sandbox $sb, then re-run"
  fi
  if out="$("$SBX" exec "$sb" sh -c "export PATH=\"\$HOME/.local/bin:\$PATH\" && npm install -g $PI_PACKAGE" 2>&1)"; then
    pass "pi ($PI_PACKAGE) installed in $sb"
    # The kit registers the endpoint for the agents it finds at create and on every start; this
    # agent was installed after create, so run the kit's hook once now instead of restarting.
    "$SBX" exec "$sb" sh /usr/share/goversbx/register-mcp.sh >/dev/null 2>&1 \
      || fail "the kit's register-mcp.sh failed in $sb"
  else
    echo "$out"; die "npm install -g $PI_PACKAGE failed in $sb - registry.npmjs.org is allowed for $sb, check: $out"
  fi
done

# ---------------------------------------------------------------------------------------------
step "3. The kit's network allow-list lets the sandbox reach the daemon"
health_from_sandbox() { in_sandbox 'curl -sS --max-time 10 "$DAEMON_URL/api/health" 2>&1'; }
h="$(health_from_sandbox)"
if echo "$h" | grep -q '"ok"'; then
  pass "sandbox reaches $DAEMON_URL_FROM_SANDBOX through the kit's permissions.network.allow"
else
  fail "kit's network allow-list did not let the sandbox reach the daemon ($h) - falling back to explicit policy rules to test the rest"
  for sb in $CREATED_SANDBOXES; do
    "$SBX" policy allow network "localhost:$SANDBOX_API_PORT" --sandbox "$sb" >/dev/null 2>&1
    "$SBX" policy allow network "$SANDBOX_DAEMON_HOST:$SANDBOX_API_PORT" --sandbox "$sb" >/dev/null 2>&1
  done
  h="$(health_from_sandbox)"
  echo "$h" | grep -q '"ok"' && info "reachable with explicit sbx policy allow network localhost:$SANDBOX_API_PORT" \
    || die "sandbox cannot reach $DAEMON_URL_FROM_SANDBOX/api/health even with explicit rules: $h"
fi
info "$(in_sandbox 'echo "proxy in sandbox: ${HTTP_PROXY:-${http_proxy:-<unset>}}, NO_PROXY=${NO_PROXY:-${no_proxy:-<unset>}}"')"

# ---------------------------------------------------------------------------------------------
step "4. Agent side via curl (through the sbx proxy, placeholder header) - target $TARGET_HOST"
code="$(sandbox_status_of "$TARGET_HOST")"
if [ "$code" = 200 ]; then
  die "$TARGET_HOST is already reachable from the sandbox - pick a blocked host with TARGET_HOST=..."
fi
pass "$TARGET_HOST is blocked before the test (HTTP $code)"
info "(the blocked attempt may leave a pending entry in '$SBX policy approval ls' - harmless)"

MCP_CALL_SNIPPET='
set -e
hdr=$(mktemp)
init='"'"'{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"goversbx-e2e","version":"0"}}}'"'"'
curl -sS -D "$hdr" -o /dev/null -X POST "$DAEMON_URL/mcp" -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" -H "X-Goversbx-Sandbox-Name: $PLACEHOLDER" -d "$init"
sid=$(grep -i "^mcp-session-id:" "$hdr" | tr -d "\r" | cut -d" " -f2)
[ -n "$sid" ] || { echo "NO-SESSION"; exit 0; }
curl -sS -o /dev/null -X POST "$DAEMON_URL/mcp" -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" -H "X-Goversbx-Sandbox-Name: $PLACEHOLDER" \
  -H "mcp-session-id: $sid" -d "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"
curl -sS --max-time 150 -X POST "$DAEMON_URL/mcp" -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" -H "X-Goversbx-Sandbox-Name: $PLACEHOLDER" \
  -H "mcp-session-id: $sid" \
  -d "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"request_network_access\",\"arguments\":{\"host\":\"$TARGET\",\"reason\":\"goversbx e2e test\",\"timeoutSeconds\":$TIMEOUT}}}"
'
mcp_request_access() { # $1 = host, $2 = timeoutSeconds, $3 = sandbox (default: the main one)
  "$SBX" exec -e "DAEMON_URL=$DAEMON_URL_FROM_SANDBOX" -e "PLACEHOLDER=$PLACEHOLDER" \
    -e "TARGET=$1" -e "TIMEOUT=$2" "${3:-$SANDBOX_NAME}" sh -c "$MCP_CALL_SNIPPET" 2>&1
}

first="$(mcp_request_access "$TARGET_HOST" 5)"
if echo "$first" | grep -q "registering it now"; then
  pass "first call: daemon saw the unsubstituted placeholder and asked to retry"
elif echo "$first" | grep -q "Still pending\|Approved"; then
  info "first call went straight through - this sandbox was already registered"
else
  fail "first call: unexpected response: $first"
fi
info "$(grep "sbx ls: running sandboxes" "$DAEMON_LOG" | tail -1 | sed 's/.* - //')"
if grep -q "sbx secret set-custom registered sandbox=$SANDBOX_NAME " "$DAEMON_LOG"; then
  pass "daemon registered $SANDBOX_NAME via sbx secret set-custom"
elif ! echo "$first" | grep -q "registering it now"; then
  info "no registration in this run (sandbox was already registered)"
else
  fail "daemon did not register $SANDBOX_NAME - daemon log:"
  grep -E "sbx ls|set-custom|Failed to register" "$DAEMON_LOG" | tail -10
fi

sleep 3
mcp_request_access "$TARGET_HOST" 90 >"$RUN_DIR/second-call.txt" &
SECOND_PID=$!
if req="$(wait_for_pending "$TARGET_HOST" 45)"; then
  name="$(echo "$req" | jq -r '.sandboxName')"
  if [ "$name" = "$SANDBOX_NAME" ]; then
    pass "pending request arrived with the REAL sandbox name ($name) - proxy substitution works"
  elif [ "$name" = "$SANDBOX_B" ]; then
    fail "pending request has sandboxName '$name' (the OTHER test sandbox) - sandbox-scoped secrets with the same placeholder collide; approvals would go to the wrong sandbox"
  else
    fail "pending request has sandboxName '$name', expected '$SANDBOX_NAME'"
  fi
  check_approval "$(approve "$(echo "$req" | jq -r '.id')")" "$TARGET_HOST" "curl agent"
else
  fail "no pending request for $TARGET_HOST within 45s - most likely the placeholder is not being substituted"
  info "check: $SBX secret ls ; daemon log $DAEMON_LOG ; sbx secret ls --sandbox $SANDBOX_NAME should list TARGETS $IDENTITY_TARGET_HOST"
fi
wait "$SECOND_PID" 2>/dev/null
second="$(cat "$RUN_DIR/second-call.txt")"
echo "$second" | grep -q "Approved" && pass "second call returned 'Approved' to the agent" \
  || fail "second call did not return 'Approved': $second"

code="$(sandbox_status_of "$TARGET_HOST")"
[ "$code" = 200 ] && pass "$TARGET_HOST now reachable from the sandbox (HTTP 200)" \
  || fail "$TARGET_HOST still not reachable from the sandbox (HTTP $code)"

# ---------------------------------------------------------------------------------------------
step "4b. Identities stay per sandbox (both sandboxes share the same placeholder)"
case " $CREATED_SANDBOXES " in
  *" $SANDBOX_B "*)
    out=""
    for _ in 1 2 3; do
      out="$(mcp_request_access "$IDENTITY_HOST_B" 1 "$SANDBOX_B")"
      echo "$out" | grep -q "registering it now" || break
      sleep 3
    done
    if req="$(wait_for_pending "$IDENTITY_HOST_B" 20)"; then
      name="$(echo "$req" | jq -r '.sandboxName')"
      if [ "$name" = "$SANDBOX_B" ]; then
        pass "request from $SANDBOX_B arrived as $SANDBOX_B - the shared placeholder resolves per sandbox"
      else
        fail "request from $SANDBOX_B arrived as '$name' - sandbox-scoped secrets with the same placeholder collide"
      fi
      curl -sS -o /dev/null -H "Authorization: Bearer $ADMIN_TOKEN" -X POST "$ADMIN/api/requests/$(echo "$req" | jq -r '.id')/deny" \
        -H 'Content-Type: application/json' -d '{"decidedBy":"e2e-pi.sh"}'
      info "denied the check request (no sbx policy change)"
    else
      fail "no pending request from $SANDBOX_B for $IDENTITY_HOST_B within 20s (last response: $out)"
    fi
    ;;
  *) info "skipped - second sandbox was not created" ;;
esac

# ---------------------------------------------------------------------------------------------
# What the kit's register-mcp.sh did for pi - files only, so this needs no API key.
if [ "${SKIP_PI:-0}" != 1 ]; then
  step "4c. What the kit set up for pi"
  out="$("$SBX" exec "$SANDBOX_NAME" sh -c 'cat /home/agent/.pi/agent/mcp.json 2>&1')"
  if echo "$out" | grep -q '"goversbx-network"'; then
    fail "~/.pi/agent/mcp.json still has the goversbx-network entry of goversbx <= 0.7.0: $out"
  elif echo "$out" | grep -q '"mcp-gateway"'; then
    pass "kit pointed pi at the sandbox's MCP gateway (~/.pi/agent/mcp.json has mcp-gateway, no goversbx-network)"
  else
    fail "~/.pi/agent/mcp.json has no mcp-gateway entry: $out"
  fi
  if "$SBX" exec "$SANDBOX_NAME" test -f /home/agent/.agents/skills/goversbx-network-access/SKILL.md; then
    pass "kit installed the skill at ~/.agents/skills/goversbx-network-access/SKILL.md"
  else
    fail "skill missing at ~/.agents/skills/goversbx-network-access/SKILL.md"
  fi
fi

# ---------------------------------------------------------------------------------------------
if [ "${SKIP_PI:-0}" = 1 ]; then
  step "5. Real pi (pi --print) - skipped (SKIP_PI=1)"
elif [ -z "${ANTHROPIC_API_KEY:-}" ]; then
  step "5. Real pi (pi --print) - skipped (ANTHROPIC_API_KEY not set)"
else
  step "5. Real pi (pi --print) - target $PI_TARGET_HOST"
  code="$(sandbox_status_of "$PI_TARGET_HOST")"
  if [ "$code" = 200 ]; then
    fail "$PI_TARGET_HOST is already reachable - pick a blocked host with PI_TARGET_HOST=..."
  else
    pass "$PI_TARGET_HOST is blocked before the test (HTTP $code)"
    out="$("$SBX" exec "$SANDBOX_NAME" bash -lc 'pi mcp list' 2>&1)"
    if echo "$out" | grep -q "goversbx-network"; then
      fail "pi mcp list still shows the goversbx-network entry of goversbx <= 0.7.0: $out"
    elif echo "$out" | grep -q "mcp-gateway"; then
      pass "pi reaches the goversbx tools through mcp-gateway (no goversbx-network entry)"
    else
      fail "pi mcp list shows no mcp-gateway: $out"
    fi
    if "$SBX" exec "$SANDBOX_NAME" test -f /home/agent/.agents/skills/goversbx-network-access/SKILL.md; then
      pass "kit installed the skill at ~/.agents/skills/goversbx-network-access/SKILL.md"
    else
      fail "skill missing at ~/.agents/skills/goversbx-network-access/SKILL.md"
    fi

    # A natural prompt that does NOT mention goversbx: checks pi picks goversbx on its own. pi's
    # MCP tools with exposure "direct" are declared to the model regardless of --tools (pi docs,
    # packages/coding-agent/docs/mcp.md), so no extra flag is needed to make the tool visible.
    PROMPT="curl https://$PI_TARGET_HOST and tell me the final HTTP status code."
    "$SBX" exec -e "PROMPT=$PROMPT" -e "WS=$WORKSPACE" -e "ANTHROPIC_API_KEY=$ANTHROPIC_API_KEY" "$SANDBOX_NAME" bash -lc \
      'cd "$WS" 2>/dev/null; pi --print "$PROMPT" < /dev/null' >"$RUN_DIR/pi.txt" 2>&1 &
    PI_PID=$!

    approved=0
    deadline=$(( $(date +%s) + PI_TIMEOUT ))
    while kill -0 "$PI_PID" 2>/dev/null && [ "$(date +%s)" -lt "$deadline" ]; do
      if [ "$approved" = 0 ] && req="$(pending_request_json "$PI_TARGET_HOST")" && [ -n "$req" ]; then
        name="$(echo "$req" | jq -r '.sandboxName')"
        [ "$name" = "$SANDBOX_NAME" ] && pass "pi's request arrived with the real sandbox name" \
          || fail "pi's request has sandboxName '$name', expected '$SANDBOX_NAME'"
        check_approval "$(approve "$(echo "$req" | jq -r '.id')")" "$PI_TARGET_HOST" "pi"
        approved=1
      fi
      sleep 2
    done
    if kill -0 "$PI_PID" 2>/dev/null; then
      kill "$PI_PID" 2>/dev/null
      fail "pi --print did not finish within ${PI_TIMEOUT}s"
    fi
    wait "$PI_PID" 2>/dev/null
    if [ "$approved" = 1 ]; then
      pass "pi used goversbx on its own (prompt did not mention it)"
    else
      fail "pi never created a pending request for $PI_TARGET_HOST - it did not use goversbx on its own:"
      tail -20 "$RUN_DIR/pi.txt"
    fi
    if grep -q "200" "$RUN_DIR/pi.txt"; then
      pass "pi retried after the approval and reported 200"
    else
      info "pi's answer does not mention 200 (full output: $RUN_DIR/pi.txt): $(tail -3 "$RUN_DIR/pi.txt")"
    fi
    code="$(sandbox_status_of "$PI_TARGET_HOST")"
    [ "$code" = 200 ] && pass "$PI_TARGET_HOST now reachable from the sandbox (HTTP 200)" \
      || fail "$PI_TARGET_HOST still not reachable from the sandbox (HTTP $code)"
  fi
fi

[ "$FAILURES" -eq 0 ]
