#!/usr/bin/env bash
# Launcher tests (test level `launcher`; spec 0003 slices 3 and 4, spec 0006 slice 1 S7/S8): drives
# scripts/goversbx `setup`, `init`, `run`, `upgrade` and the pass-through against
# scripts/testing/fake-sbx and the real daemon jar in dry-run, and the kit's register-mcp.sh in fake
# homes.
# One daemon on free ports, a temp state dir, a temp HOME (so ~/.sbxenv.yaml is a test file) and a
# temp config dir; nothing on the machine is touched. A `curl` shim on PATH records every call the
# launcher makes to the daemon (and puts the /api/sandboxes/ ones into fake-sbx's calls.log, for
# order). Part of `./gradlew check` (:daemon:launcherTest), runnable alone after
# `./gradlew :daemon:shadowJar`:
#
#   scripts/testing/test-launcher.sh
#
# bash 3.2 compatible (macOS), needs curl and java.
set -u
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
# macOS's $TMPDIR ends in "/"; a doubled slash would make the paths printed here differ from the
# normalized ones the daemon prints (first seen on the release runner).
tmp_base="${TMPDIR:-/tmp}"; tmp_base="${tmp_base%/}"
TMP="$(mktemp -d "$tmp_base/goversbx-launcher-test.XXXXXX")"
export FAKE_SBX_STATE="$TMP/sbx" SBX="$REPO/scripts/testing/fake-sbx"
export GOVERSBX_STATE_DIR="$TMP/state" XDG_CONFIG_HOME="$TMP/config" GOVERSBX_SBX_DRY_RUN=true
export GOVERSBX_AUTO_OPEN_DASHBOARD=false
export GOVERSBX_SANDBOX_API_PORT=$((20000 + RANDOM % 20000)) GOVERSBX_ADMIN_PORT=$((40001 + RANDOM % 20000))
export HOME="$TMP/home"
mkdir -p "$HOME"
# This may run inside a sandbox, which has a gateway of its own: every register-mcp.sh case says
# itself whether there is one.
unset MCP_GATEWAY_URL MCP_SENTINEL_TOKEN_NAME
L="$REPO/scripts/goversbx"
KIT="$REPO/sandbox-kit/kits/goversbx"
DEFAULTS="$HOME/.sbxenv.yaml"
ADMIN="http://127.0.0.1:$GOVERSBX_ADMIN_PORT"
CALLS="$FAKE_SBX_STATE/calls.log"
failures=0

cleanup() { "$L" stop >/dev/null 2>&1; rm -rf "$TMP"; }
trap cleanup EXIT

pass() { printf 'PASS  %s\n' "$1"; }
fail() { printf 'FAIL  %s\n      %s\n' "$1" "$2"; failures=$((failures + 1)); }

workspace() { # $1 = dir name; prints the path of a new, empty project directory
  local ws="$TMP/ws/$1"
  mkdir -p "$ws"
  echo "$ws"
}

# The curl shim: logs its arguments, notes daemon calls about a sandbox in the sbx call log, then
# runs the real curl.
export REAL_CURL CURL_LOG="$TMP/curl.log"
REAL_CURL="$(command -v curl)" || { echo "curl not found"; exit 1; }
mkdir -p "$TMP/bin" "$FAKE_SBX_STATE"
cat > "$TMP/bin/curl" <<'SHIM'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$CURL_LOG"
for a in "$@"; do
  case "$a" in */api/sandboxes/*)
    printf 'curl %s\n' "${a#*/api/}" >> "$FAKE_SBX_STATE/calls.log"
    # FAKE_REGISTER_REFUSAL=1: the daemon answers that it did not register the sandbox, the way it
    # does for one in dynamic MCP mode (body, then the status line the launcher asks for with -w).
    if [ -n "${FAKE_REGISTER_REFUSAL:-}" ]; then
      printf '{"sandboxName":"x","applied":false,"output":"it is in dynamic MCP mode\\nrecreate it: goversbx run"}\n200'
      exit 0
    fi ;;
  esac
done
exec "$REAL_CURL" "$@"
SHIM
chmod +x "$TMP/bin/curl"
PATH="$TMP/bin:$PATH"
: > "$CALLS"; : > "$CURL_LOG"

line_of() { grep -n -x -F -- "$1" "$CALLS" | head -n 1 | cut -d: -f1; }
count_of() { grep -c -x -F -- "$1" "$CALLS"; }
registrations_of() { count_of "curl sandboxes/$1/register"; }
calls() { tr '\n' '|' < "$CALLS"; }
# The launcher's calls alone: on register the daemon itself asks sbx (`ls`, `inspect`, always with
# `--no-input`, which the launcher never passes) - not part of these sequences.
launcher_calls() { grep -v -e ' --no-input$' "$CALLS" | tr '\n' '|'; }
daemon_up() { "$REAL_CURL" -s --max-time 2 "$ADMIN/api/health" 2>/dev/null | grep -q '"ok"'; }
ANCHOR_URL="http://127.0.0.1:$GOVERSBX_SANDBOX_API_PORT/mcp/setup"
anchors() { grep -c '^ *- name: goversbx$' "$DEFAULTS"; }               # goversbx entries under mcp.servers
anchor_urls() { grep -c "^ *url: $ANCHOR_URL\$" "$DEFAULTS"; }

# --- before any daemon runs -------------------------------------------------------------------

# S11: no default agent and no terminal - exit 3, the command to run, no file.
out="$("$L" setup </dev/null 2>&1)"; rc=$?
if [ "$rc" -eq 3 ] && printf '%s' "$out" | grep -q -- "goversbx setup --agent <name>" && [ ! -e "$DEFAULTS" ]; then
  pass "S11 setup without an agent and without a terminal: exit 3, nothing written"
else fail "S11 setup needs an agent" "rc=$rc out=$out"; fi

# S16: the old form and unknown flags are refused before anything starts.
ws="$(workspace sixteen)"; : > "$CALLS"
out1="$(cd "$ws" && "$L" run claude "$ws" 2>&1)"; rc1=$?
out2="$(cd "$ws" && "$L" run --detach 2>&1)"; rc2=$?
if [ "$rc1" -eq 1 ] && [ "$rc2" -eq 1 ] && printf '%s' "$out1" | grep -q "takes no agent or path any more" \
   && printf '%s' "$out2" | grep -q "goversbx env run" && [ "$(printf '%s\n' "$out1" | wc -l)" -eq 1 ] \
   && [ ! -s "$CALLS" ] && ! daemon_up && [ ! -e "$ws/sbxenv.yaml" ]; then
  pass "S16 'run <agent> <path>' and unknown flags: one line, exit 1, no sbx call, no daemon"
else fail "S16 old form refused" "rc1=$rc1 rc2=$rc2 out1=$out1 out2=$out2 calls=$(calls)"; fi

# S21: everything else is sbx's - same arguments, sbx's exit status, no daemon.
: > "$CALLS"
"$L" ls --format json >/dev/null 2>&1; rc_ls=$?
"$L" policy log >/dev/null 2>&1
(cd "$(workspace twentyone)" && printf 'agent: shell\n' > sbxenv.yaml && "$L" env rm --force >/dev/null 2>&1)
"$L" sbx stop x >/dev/null 2>&1
"$L" nonsense-verb a b >/dev/null 2>&1; rc_bad=$?
out="$("$L" stop x 2>&1)"; rc_stop=$?
if [ "$rc_ls" -eq 0 ] && [ "$rc_bad" -eq 1 ] && [ "$(calls)" = "ls --format json|policy log|env rm --force|stop x|nonsense-verb a b|" ] \
   && [ "$rc_stop" -eq 1 ] && printf '%s' "$out" | grep -q "goversbx sbx stop x" && ! daemon_up; then
  pass "S21 pass-through: sbx gets the arguments unchanged, its status comes back, no daemon"
else fail "S21 pass-through" "rc_ls=$rc_ls rc_bad=$rc_bad rc_stop=$rc_stop calls=$(calls) out=$out"; fi

# Spec 0006 S7: sbx older than 0.55.0 - one line that names both ways out, exit 1, nothing written.
out="$(FAKE_SBX_VERSION=0.54.1 "$L" setup --agent claude 2>&1)"; rc=$?
out_old="$(FAKE_SBX_VERSION=0.49.2 "$L" setup --agent claude 2>&1)"; rc_old=$?
if [ "$rc" -eq 1 ] && [ "$rc_old" -eq 1 ] && printf '%s' "$out" | grep -q "sbx 0.55.0 or newer is needed, found 0.54.1" \
   && printf '%s' "$out" | grep -q "update sbx, or stay on goversbx 0.7.0" && [ "$(printf '%s\n' "$out" | wc -l)" -eq 1 ] \
   && printf '%s' "$out_old" | grep -q "found 0.49.2" && [ ! -e "$DEFAULTS" ]; then
  pass "0006 S7 setup refuses an sbx older than 0.55.0 and says: update sbx or stay on goversbx 0.7.0"
else fail "0006 S7 old sbx" "rc=$rc out=$out rc_old=$rc_old out_old=$out_old"; fi

# S1 (through the launcher) and spec 0006 S7: setup --agent writes the user defaults - agent, kit
# and exactly one goversbx MCP entry, no daemonPort; a second run says nothing.
out="$("$L" setup --agent claude 2>&1)"; rc=$?
again="$("$L" setup 2>&1)"; rc_again=$?
if [ "$rc" -eq 0 ] && grep -q '^agent: claude$' "$DEFAULTS" && grep -q -F -- "- source: $KIT" "$DEFAULTS" \
   && [ "$(anchors)" -eq 1 ] && [ "$(anchor_urls)" -eq 1 ] && ! grep -q "daemonPort" "$DEFAULTS" \
   && printf '%s' "$out" | grep -q "~/.sbxenv.yaml: created" \
   && [ "$rc_again" -eq 0 ] && [ -z "$again" ]; then
  pass "0006 S7 setup --agent creates ~/.sbxenv.yaml with agent, kit and one goversbx MCP entry; a second run is silent"
else fail "0006 S7 setup creates the defaults" "rc=$rc out=$out again=$again file=$(cat "$DEFAULTS" 2>/dev/null)"; fi

# Spec 0006 S7: the entry follows the daemon's port, stays the only one, and the user's own
# mcp.servers entries are not touched; --check reports it like the kit entry.
cp "$DEFAULTS" "$TMP/defaults.keep"
sed "s|^    - name: goversbx\$|    - name: mine   # theirs\\
      url: https://mcp.example.com/mcp\\
    - name: goversbx|" "$TMP/defaults.keep" > "$DEFAULTS"
cp "$DEFAULTS" "$TMP/defaults.mine"
quiet="$("$L" setup 2>&1)"
check="$(GOVERSBX_SANDBOX_API_PORT=9123 "$L" setup --check 2>&1)"; rc_check=$?
moved="$(GOVERSBX_SANDBOX_API_PORT=9123 "$L" setup 2>&1)"; rc_moved=$?
n_moved="$(anchors)/$(grep -c '^ *url: http://127.0.0.1:9123/mcp/setup$' "$DEFAULTS")/$(grep -c 'name: mine   # theirs' "$DEFAULTS")"
back="$("$L" setup 2>&1)"
if [ -z "$quiet" ] && [ "$rc_check" -eq 2 ] && printf '%s' "$check" | grep -q "goversbx MCP entry URL set to http://127.0.0.1:9123/mcp/setup" \
   && [ "$rc_moved" -eq 0 ] && printf '%s' "$moved" | grep -q "goversbx MCP entry URL set to" && [ "$n_moved" = "1/1/1" ] \
   && cmp -s "$DEFAULTS" "$TMP/defaults.mine" && printf '%s' "$back" | grep -q "$ANCHOR_URL"; then
  pass "0006 S7 the goversbx MCP entry follows the port, stays one, leaves the user's servers alone; --check reports it"
else fail "0006 S7 anchor" "quiet=$quiet rc_check=$rc_check check=$check moved=$moved n=$n_moved back=$back file=$(cat "$DEFAULTS")"; fi
cp "$TMP/defaults.keep" "$DEFAULTS"

# S20: init.
ws="$(workspace twenty)"
out="$(cd "$ws" && "$L" init 2>&1)"
expected='schemaVersion: "1"
workspace: .
# kits:               # project mixins; goversbx itself comes from ~/.sbxenv.yaml
#   - docker.io/sbx/playwright:1.61.1'
plain="$(cat "$ws/sbxenv.yaml")"
out_again="$(cd "$ws" && "$L" init 2>&1)"; rc_again=$?
out_agent="$(cd "$ws" && "$L" init --agent codex 2>&1)"; rc_agent=$?
ws_b="$(workspace twenty-b)"; (cd "$ws_b" && "$L" init --agent codex >/dev/null 2>&1)
ws_c="$(workspace twenty-c)"; (cd "$ws_c" && "$L" init --agent claude >/dev/null 2>&1)
if [ "$plain" = "$expected" ] && [ "$(cat "$ws/sbxenv.yaml")" = "$expected" ] && [ "$rc_again" -eq 0 ] \
   && printf '%s' "$out_again" | grep -q "left as it is" && [ "$rc_agent" -eq 1 ] \
   && [ "$(sed -n 2p "$ws_b/sbxenv.yaml")" = "agent: codex" ] && ! grep -q '^agent:' "$ws_c/sbxenv.yaml" && ! daemon_up; then
  pass "S20 init: scaffold, agent line only when it differs from the default, an existing file is left alone"
else fail "S20 init" "plain=$plain out=$out again=$out_again rc_agent=$rc_agent b=$(cat "$ws_b/sbxenv.yaml")"; fi

# --- with the daemon ----------------------------------------------------------------------------

# Started from a project directory, like `goversbx run` does.
(cd "$(workspace start-from-here)" && "$L" start >/dev/null 2>&1) \
  || { echo "daemon did not start"; tail -20 "$GOVERSBX_STATE_DIR/daemon.log"; exit 1; }
requests() { "$REAL_CURL" -s -H "Authorization: Bearer $(cat "$GOVERSBX_STATE_DIR/admin-token")" "$ADMIN/api/requests"; }

# Security review (0004) finding 1: the daemon - and with it every glab/sbx it spawns - runs in the
# state dir, never in the directory it was started from (a project a sandbox can write to).
pid="$(cat "$GOVERSBX_STATE_DIR/daemon.pid")"
cwd="$(readlink "/proc/$pid/cwd" 2>/dev/null || lsof -a -p "$pid" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p')"
if [ -n "$cwd" ] && [ "$cwd" = "$(cd "$GOVERSBX_STATE_DIR" && pwd -P)" ]; then
  pass "the daemon runs in the state dir, not in the directory it was started from"
else fail "daemon working directory" "pid=$pid cwd=$cwd state=$GOVERSBX_STATE_DIR"; fi

# S12: empty directory - scaffold, then plan -> create -> register -> run, never with a path.
ws="$(workspace twelve)"; : > "$CALLS"
out="$(cd "$ws" && "$L" run 2>&1)"; rc=$?
p="$(line_of "env plan")"; c="$(line_of "env create")"; g="$(line_of "curl sandboxes/claude-twelve/register")"; r="$(line_of "env run")"
if [ "$rc" -eq 0 ] && [ "$(cat "$ws/sbxenv.yaml")" = "$expected" ] && [ -n "$p" ] && [ -n "$c" ] && [ -n "$g" ] && [ -n "$r" ] \
   && [ "$p" -lt "$c" ] && [ "$c" -lt "$g" ] && [ "$g" -lt "$r" ] && ! grep -q "^env .*$TMP" "$CALLS" \
   && grep -q 'mcp load goversbx-claude-twelve --sandbox claude-twelve' "$GOVERSBX_STATE_DIR/daemon.log" \
   && printf '%s' "$out" | grep -q "wrote sbxenv.yaml" && [ "$(requests)" = "[]" ]; then
  pass "S12 new project: scaffold, env plan, env create, register, env run - no path argument"
else fail "S12 new project" "rc=$rc p=$p c=$c g=$g r=$r calls=$(calls) out=$out"; fi

# S14: the sandbox exists - no create, nothing asked of the daemon, env run once.
: > "$CALLS"
out="$(cd "$ws" && "$L" run 2>&1)"; rc=$?
if [ "$rc" -eq 0 ] && [ "$(count_of "env create")" -eq 0 ] && [ "$(registrations_of claude-twelve)" -eq 0 ] \
   && [ "$(count_of "env run")" -eq 1 ] && ! printf '%s' "$out" | grep -q "dynamic MCP mode"; then
  pass "S14 existing sandbox (static, created after setup): attached as-is, no create, nothing asked of the daemon"
else fail "S14 existing sandbox" "rc=$rc calls=$(calls) out=$out"; fi

# S13: an existing sbxenv.yaml is byte-identical afterwards (and decides agent and name).
ws="$(workspace thirteen)"; : > "$CALLS"
printf '# mine\nschemaVersion: "1"\nagent: shell\nname: my-own\nworkspace: .\nenv:\n  A: b\n' > "$ws/sbxenv.yaml"
cp "$ws/sbxenv.yaml" "$TMP/thirteen.before"
out="$(cd "$ws" && "$L" run 2>&1)"
if cmp -s "$ws/sbxenv.yaml" "$TMP/thirteen.before" && [ "$(registrations_of my-own)" -eq 1 ] \
   && ! printf '%s' "$out" | grep -q "wrote sbxenv.yaml"; then
  pass "S13 an existing sbxenv.yaml is left byte-identical; its name is the one registered"
else fail "S13 existing project file" "out=$out calls=$(calls)"; fi

# S15: --name, --force and agent arguments reach the right sbx calls.
ws="$(workspace fifteen)"; : > "$CALLS"
out="$(cd "$ws" && "$L" run --name n7 --force -- --resume 2>&1)"
if [ "$(launcher_calls)" = "version|env plan --name n7|ls --format json|env create --name n7 --force|curl sandboxes/n7/register|env run --name n7 --force -- --resume|" ]; then
  pass "S15 --name, --force and '-- ARGS' are passed to plan, create and run"
else fail "S15 flags" "calls=$(calls) out=$out"; fi

# --agent: reaches the scaffold; refused with an existing file before anything runs.
ws="$(workspace agent)"; : > "$CALLS"
(cd "$ws" && "$L" run --agent codex >/dev/null 2>&1)
out="$(cd "$ws" && "$L" run --agent codex 2>&1)"; rc=$?
if [ "$(sed -n 2p "$ws/sbxenv.yaml")" = "agent: codex" ] && [ "$(registrations_of codex-agent)" -eq 1 ] \
   && [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "set agent: in sbxenv.yaml" && [ "$(count_of "env run")" -eq 1 ]; then
  pass "run --agent writes it into the scaffold; with an existing sbxenv.yaml it is refused"
else fail "run --agent" "rc=$rc out=$out file=$(cat "$ws/sbxenv.yaml") calls=$(calls)"; fi

# S17: create fails - its status and output, no register, no run.
ws="$(workspace seventeen)"; : > "$CALLS"
out="$(cd "$ws" && FAKE_SBX_CREATE_FAIL=1 "$L" run 2>&1)"; rc=$?
out_tty="$(cd "$ws" && FAKE_SBX_NEEDS_APPROVAL=1 "$L" run 2>&1)"; rc_tty=$?
if [ "$rc" -eq 3 ] && printf '%s' "$out" | grep -q "fake create failure" && [ "$(count_of "env run")" -eq 0 ] \
   && [ "$(registrations_of claude-seventeen)" -eq 0 ] && ! grep -q -- 'claude-seventeen' "$GOVERSBX_STATE_DIR/daemon.log" \
   && [ "$rc_tty" -eq 1 ] && printf '%s' "$out_tty" | grep -q -- "--force"; then
  pass "S17 create fails or is not approved: status and message passed on, nothing else runs"
else fail "S17 create fails" "rc=$rc out=$out rc_tty=$rc_tty out_tty=$out_tty calls=$(calls)"; fi

# S18: daemon trouble never blocks (wrong token).
ws="$(workspace eighteen)"; : > "$CALLS"
out="$(cd "$ws" && GOVERSBX_ADMIN_TOKEN=wrong "$L" run 2>&1)"
if [ "$(printf '%s' "$out" | grep -c WARNING)" -eq 1 ] && [ "$(count_of "env run")" -eq 1 ]; then
  pass "S18 registration fails: one warning, attached anyway"
else fail "S18 daemon trouble" "$out"; fi

# S19: a stale kit path is corrected before the plan; a duplicate goes; the rest of the file stays.
# Spec 0006 S7: the file is a 0.7.0 one - its entry pins daemonPort and there is no MCP entry yet.
ws="$(workspace nineteen)"; : > "$CALLS"
printf '# my defaults\nschemaVersion: "1"\nagent: claude   # default\nworkspace: ${{ env.projectDir }}\nkits:\n  - docker.io/sbx/playwright:1.61.1\n  - source: /old/place/share/goversbx/kits/goversbx\n    args:\n      daemonPort: "9001"\n  - /older/kits/goversbx\n' > "$DEFAULTS"
out="$(cd "$ws" && "$L" run 2>&1)"
wanted="$(printf '# my defaults\nschemaVersion: "1"\nagent: claude   # default\nworkspace: ${{ env.projectDir }}\nkits:\n  - docker.io/sbx/playwright:1.61.1\n  - source: %s\nmcp:\n  servers:\n    - name: goversbx\n      url: %s' "$KIT" "$ANCHOR_URL")"
if [ "$(cat "$DEFAULTS")" = "$wanted" ] && printf '%s' "$out" | grep -q "~/.sbxenv.yaml: goversbx kit path corrected" \
   && printf '%s' "$out" | grep -q "~/.sbxenv.yaml: daemonPort removed" && printf '%s' "$out" | grep -q "~/.sbxenv.yaml: goversbx MCP entry added" \
   && grep -q "/old/place" "$DEFAULTS.goversbx-bak" && [ "$(line_of "version")" -lt "$(line_of "env plan")" ] \
   && [ "$(count_of "env run")" -eq 1 ]; then
  pass "S19 a stale 0.7.0 entry is corrected (path, no daemonPort, MCP entry added, with a backup) before env plan; everything else is untouched"
else fail "S19 stale path" "out=$out file=$(cat "$DEFAULTS")"; fi

# The project file lists the goversbx kit too: one warning, the run continues.
ws="$(workspace dup)"; : > "$CALLS"
printf 'schemaVersion: "1"\nworkspace: .\nkits:\n  - source: /somewhere/kits/goversbx\n' > "$ws/sbxenv.yaml"
out="$(cd "$ws" && "$L" run 2>&1)"
if [ "$(printf '%s' "$out" | grep -c "lists the goversbx kit too")" -eq 1 ] && [ "$(count_of "env run")" -eq 1 ]; then
  pass "a goversbx kit in the project file is one warning, not a failure"
else fail "duplicate kit warning" "$out"; fi

# A plan the launcher cannot read: no create of its own, one warning, env run does the rest.
ws="$(workspace noname)"; : > "$CALLS"
out="$(cd "$ws" && FAKE_SBX_PLAN_NO_NAME=1 "$L" run 2>&1)"; rc=$?
if [ "$rc" -eq 0 ] && [ "$(printf '%s' "$out" | grep -c WARNING)" -eq 1 ] && [ "$(count_of "env create")" -eq 0 ] \
   && [ "$(count_of "env run")" -eq 1 ] && ! grep -q "^curl sandboxes/" "$CALLS"; then
  pass "an unreadable plan: one warning, no pre-registration, env run still runs"
else fail "unreadable plan" "rc=$rc out=$out calls=$(calls)"; fi

# The plan fails: sbx's message and status, nothing else.
ws="$(workspace planfail)"; : > "$CALLS"
out="$(cd "$ws" && FAKE_SBX_PLAN_FAIL=1 "$L" run 2>&1)"; rc=$?
if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "fake plan failure" && [ "$(count_of "env run")" -eq 0 ] \
   && [ "$(count_of "env create")" -eq 0 ]; then
  pass "a failing plan ends the run with sbx's message and status, before create"
else fail "plan fails" "rc=$rc out=$out calls=$(calls)"; fi

# S22: status reports the state of the user defaults.
ok="$("$L" status 2>&1 | sed -n 3p)"
grep -v "kits/goversbx" "$DEFAULTS" | grep -v -e "args:" -e "daemonPort" > "$TMP/d" && cp "$TMP/d" "$DEFAULTS"
drift="$("$L" status 2>&1 | sed -n 3p)"
if [ "$ok" = "user defaults: ok" ] && [ "$drift" = "user defaults: 1 finding(s) - run goversbx setup" ]; then
  pass "S22 status shows 'user defaults: ok' and the finding count after the entry was removed"
else fail "S22 status" "ok=$ok drift=$drift"; fi

# help shows goversbx's verbs, then sbx's.
help="$("$L" help 2>&1)"
if printf '%s' "$help" | grep -q "goversbx sbx ARGS" && printf '%s' "$help" | grep -q "goversbx upgrade \[NAME\]" \
   && printf '%s' "$help" | grep -q "Needs: sbx >= 0.55" && printf '%s' "$help" | grep -q "fake sbx help"; then
  pass "help prints goversbx's verbs and then sbx's"
else fail "help" "$help"; fi

# --- goversbx upgrade (spec 0003 slice 4) ---------------------------------------------------------

"$L" setup >/dev/null 2>&1      # S22 removed the kit entry; put it back
PORT="$GOVERSBX_SANDBOX_API_PORT"
plain_sandbox() { # $1 = name, $2 = workspace: a sandbox created by plain sbx, without the kit, in static MCP mode
  "$SBX" create --name "$1" --static-mcp none claude "$2" >/dev/null
}
dynamic_sandbox() { # $1 = name, $2 = workspace: what a plain `sbx create` gives - dynamic MCP mode
  "$SBX" create --name "$1" claude "$2" >/dev/null
}
# Everything the launcher has to say about a dynamic sandbox (spec 0006 P7).   $1 = output, $2 = name
says_recreate() {
  printf '%s' "$1" | grep -q "$2 is in dynamic MCP mode" && printf '%s' "$1" | grep -q "sbx fixes the MCP mode when a sandbox is created" \
    && printf '%s' "$1" | grep -q "sbx rm $2 " && printf '%s' "$1" | grep -q "goversbx run" \
    && printf '%s' "$1" | grep -q "What lives only inside the sandbox is lost; the workspace is not."
}

# S5: no sandbox for this directory.
ws="$(workspace up-none)"; : > "$CALLS"
out="$(cd "$ws" && "$L" upgrade 2>&1)"; rc=$?
if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "start one with: goversbx run" && [ "$(grep -c '^kit add' "$CALLS")" -eq 0 ]; then
  pass "S5 upgrade without a sandbox for the directory: the 'goversbx run' hint, exit 1"
else fail "S5 no candidate" "rc=$rc out=$out calls=$(calls)"; fi

# S3: one sandbox for the directory, without the kit.
ws="$(workspace up-one)"; plain_sandbox up1 "$ws"; : > "$CALLS"
out="$(cd "$ws" && "$L" upgrade 2>&1)"; rc=$?
if [ "$rc" -eq 0 ] && [ "$(launcher_calls)" = "version|ls --format json|inspect up1 --format json|kit add up1 $KIT|curl sandboxes/up1/register|" ] \
   && printf '%s' "$out" | grep -q "run this in a terminal" && printf '%s' "$out" | grep -q "up1 has goversbx now"; then
  pass "S3 upgrade of a static sandbox: ls, inspect, kit add (no kit args), register"
else fail "S3 upgrade" "rc=$rc out=$out calls=$(calls)"; fi

# S6: it has the kit now - nothing to do; --refresh re-applies; another install's kit is replaced.
: > "$CALLS"
out="$(cd "$ws" && "$L" upgrade 2>&1)"; rc=$?
n_plain="$(grep -c '^kit add' "$CALLS")"
(cd "$ws" && "$L" upgrade --refresh >/dev/null 2>&1); n_refresh="$(grep -c '^kit add' "$CALLS")"
echo "/another/install/share/goversbx/kits/goversbx" > "$FAKE_SBX_STATE/kits-up1"
out_other="$(cd "$ws" && "$L" upgrade 2>&1)"; n_other="$(grep -c '^kit add' "$CALLS")"
if [ "$rc" -eq 0 ] && printf '%s' "$out" | grep -q "up1 already has the goversbx kit" && [ "$n_plain" -eq 0 ] \
   && [ "$n_refresh" -eq 1 ] && [ "$n_other" -eq 2 ] && printf '%s' "$out_other" | grep -q "from /another/install/share/goversbx/kits/goversbx - replacing" \
   && ! printf '%s' "$out_other" | grep -q "run this in a terminal"; then
  pass "S6 a sandbox with the kit is left alone; --refresh and another install's kit re-apply it"
else fail "S6 already has" "rc=$rc out=$out n=$n_plain/$n_refresh/$n_other other=$out_other"; fi

# S4: several sandboxes for the directory - listed, nothing upgraded; a name picks one.
plain_sandbox up2 "$ws"; : > "$CALLS"
out="$(cd "$ws" && "$L" upgrade 2>&1)"; rc=$?
n_listed="$(grep -c '^kit add' "$CALLS")"
(cd "$(workspace elsewhere)" && "$L" upgrade up2 >/dev/null 2>&1); rc_named=$?
if [ "$rc" -eq 1 ] && [ "$n_listed" -eq 0 ] && printf '%s' "$out" | grep -q "  up1  (claude, running, has the goversbx kit)" \
   && printf '%s' "$out" | grep -q "  up2  (claude, running, no goversbx kit)" && printf '%s' "$out" | grep -q "goversbx upgrade <name>" \
   && [ "$rc_named" -eq 0 ] && [ "$(count_of "kit add up2 $KIT")" -eq 1 ] && [ "$(grep -c '^kit add up1' "$CALLS")" -eq 0 ]; then
  pass "S4 several candidates are listed with their kit state and none is touched; a name upgrades that one"
else fail "S4 several candidates" "rc=$rc out=$out rc_named=$rc_named calls=$(calls)"; fi

# S8: kit add fails - sbx's message and status, one line naming --exec, nothing else. Also: the
# warning about attached sessions.
ws="$(workspace up-fail)"; plain_sandbox up3 "$ws"; : > "$CALLS"
out="$(cd "$ws" && FAKE_SBX_KIT_ADD_FAIL=1 FAKE_SBX_SESSIONS=2 "$L" upgrade 2>&1)"; rc=$?
if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "was created before shell shipped as a kit" \
   && [ "$(printf '%s' "$out" | grep -c "goversbx upgrade up3 --exec")" -eq 1 ] && [ "$(count_of "kit add up3 $KIT")" -eq 1 ] \
   && printf '%s' "$out" | grep -q "up3 is running with 2 session(s)" && [ "$(registrations_of up3)" -eq 0 ] \
   && ! grep -q "^policy\|^cp\|^exec" "$CALLS"; then
  pass "S8 kit add fails: sbx's message and status, the --exec hint, no fallback by itself, no register"
else fail "S8 kit add fails" "rc=$rc out=$out calls=$(calls)"; fi

# S7: --exec - payload, setup script, register; no kit add and (0.8.0) no network rule: sandboxes do
# not call the daemon any more.
: > "$CALLS"
out="$(cd "$ws" && FAKE_SBX_EXEC_NOOP=1 "$L" upgrade up3 --exec 2>&1)"; rc=$?
c="$(grep -n "^cp $KIT/stage/usr/share/goversbx up3:/home/agent/.local/share/goversbx\$" "$CALLS" | cut -d: -f1)"
m="$(line_of "exec -u root up3 chmod -R a+rX /home/agent/.local/share/goversbx")"
e="$(line_of "exec up3 sh /home/agent/.local/share/goversbx/register-mcp.sh")"
g="$(line_of "curl sandboxes/up3/register")"
if [ "$rc" -eq 0 ] && [ -n "$c" ] && [ -n "$m" ] && [ -n "$e" ] && [ -n "$g" ] && [ "$c" -lt "$m" ] && [ "$m" -lt "$e" ] && [ "$e" -lt "$g" ] \
   && [ "$(grep -c '^kit add' "$CALLS")" -eq 0 ] && ! grep -q "^policy" "$CALLS" && ! grep -q "GOVERSBX_DAEMON" "$CALLS" \
   && printf '%s' "$out" | grep -q "gone when the sandbox is recreated"; then
  pass "S7 upgrade --exec: cp, chmod as root, register-mcp.sh, register - no kit add, no network rule, and it says what it is not"
else fail "S7 exec fallback" "rc=$rc c=$c m=$m e=$e g=$g out=$out calls=$(calls)"; fi

# S7 with GOVERSBX_GITLAB_URL set: it reaches register-mcp.sh (epic 0004 slice 2).
: > "$CALLS"
(cd "$ws" && FAKE_SBX_EXEC_NOOP=1 GOVERSBX_GITLAB_URL=https://gitlab.example.com "$L" upgrade up3 --exec >/dev/null 2>&1); rc=$?
if [ "$rc" -eq 0 ] && [ "$(count_of "exec -e GOVERSBX_GITLAB_URL=https://gitlab.example.com up3 sh /home/agent/.local/share/goversbx/register-mcp.sh")" -eq 1 ]; then
  pass "S7 upgrade --exec passes GOVERSBX_GITLAB_URL to register-mcp.sh when set (and not otherwise, above)"
else fail "S7 exec gitlab url" "rc=$rc calls=$(calls)"; fi

# sbx cannot tell: nothing is done.
out="$(cd "$ws" && FAKE_SBX_INSPECT_FAIL=1 "$L" upgrade up3 2>&1)"; rc=$?
if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "nothing done"; then
  pass "upgrade does nothing when sbx inspect gives nothing usable"
else fail "inspect fails" "rc=$rc out=$out"; fi

# S9: goversbx run on an existing sandbox without the kit hints at upgrade; with the kit it does not.
ws="$(workspace nine)"; plain_sandbox claude-nine "$ws"; : > "$CALLS"
out="$(cd "$ws" && "$L" run 2>&1)"
(cd "$ws" && "$L" upgrade >/dev/null 2>&1)
out_after="$(cd "$ws" && "$L" run 2>&1)"
if [ "$(printf '%s' "$out" | grep -c "claude-nine has no goversbx kit - add it with: goversbx upgrade claude-nine")" -eq 1 ] \
   && [ "$(count_of "env run")" -eq 2 ] && [ "$(count_of "env create")" -eq 0 ] && ! printf '%s' "$out_after" | grep -q "no goversbx kit"; then
  pass "S9 run on a sandbox without the kit: one hint naming 'goversbx upgrade', still attaches; none once it has the kit"
else fail "S9 run hint" "out=$out after=$out_after calls=$(calls)"; fi

# --- spec 0006 slice 1, S7: dynamic MCP mode -------------------------------------------------------

# upgrade refuses a dynamic sandbox before kit add, and before --exec: nothing is changed.
ws="$(workspace up-dyn)"; dynamic_sandbox dyn1 "$ws"; : > "$CALLS"
out="$(cd "$ws" && "$L" upgrade 2>&1)"; rc=$?
out_exec="$(cd "$ws" && FAKE_SBX_EXEC_NOOP=1 "$L" upgrade dyn1 --exec 2>&1)"; rc_exec=$?
if [ "$rc" -eq 1 ] && [ "$rc_exec" -eq 1 ] && says_recreate "$out" dyn1 && says_recreate "$out_exec" dyn1 \
   && ! grep -q "^kit add\|^cp\|^exec\|^policy" "$CALLS" && [ "$(registrations_of dyn1)" -eq 0 ] \
   && ! printf '%s' "$out$out_exec" | grep -q "has goversbx now"; then
  pass "0006 S7 upgrade (also --exec) refuses a dynamic sandbox before changing anything and says how to recreate it"
else fail "0006 S7 upgrade dynamic" "rc=$rc/$rc_exec out=$out out_exec=$out_exec calls=$(calls)"; fi

# run on an existing dynamic sandbox says the same, once, and still attaches (no kit hint: upgrade
# could not help).
ws="$(workspace dyn)"; dynamic_sandbox claude-dyn "$ws"; : > "$CALLS"
out="$(cd "$ws" && "$L" run 2>&1)"; rc=$?
if [ "$rc" -eq 0 ] && says_recreate "$out" claude-dyn && [ "$(printf '%s' "$out" | grep -c "is in dynamic MCP mode")" -eq 1 ] \
   && ! printf '%s' "$out" | grep -q "goversbx upgrade" && [ "$(count_of "env run")" -eq 1 ] && [ "$(count_of "env create")" -eq 0 ] \
   && [ "$(registrations_of claude-dyn)" -eq 0 ]; then
  pass "0006 S7 run on an existing dynamic sandbox: says it must be removed and created again, then attaches"
else fail "0006 S7 run dynamic" "rc=$rc out=$out calls=$(calls)"; fi

# The daemon refuses a registration (applied=false): its reason is printed; upgrade does not claim
# success, run still attaches.
ws="$(workspace up-refused)"; plain_sandbox up5 "$ws"; : > "$CALLS"
out="$(cd "$ws" && FAKE_REGISTER_REFUSAL=1 "$L" upgrade 2>&1)"; rc=$?
ws="$(workspace refused)"
out_run="$(cd "$ws" && FAKE_REGISTER_REFUSAL=1 "$L" run 2>&1)"; rc_run=$?
if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "the daemon did not register up5:" \
   && printf '%s' "$out" | grep -q "  it is in dynamic MCP mode" && printf '%s' "$out" | grep -q "  recreate it: goversbx run" \
   && ! printf '%s' "$out" | grep -q "has goversbx now" \
   && [ "$rc_run" -eq 0 ] && printf '%s' "$out_run" | grep -q "the daemon did not register claude-refused:" \
   && printf '%s' "$out_run" | grep -q "attached to claude-refused"; then
  pass "0006 S7 a registration the daemon refuses: its reason is printed, upgrade exits 1, run still attaches"
else fail "0006 S7 refused registration" "rc=$rc out=$out rc_run=$rc_run out_run=$out_run"; fi

if grep -q -- "--kit-arg" "$CALLS" "$CURL_LOG" || grep -q "daemonPort" "$DEFAULTS"; then
  fail "0006 S7 no daemonPort anywhere" "calls=$(calls)"
else pass "0006 S7 neither run nor upgrade passes a daemonPort kit arg, and the defaults carry none"; fi

# S10: outside the kit, register-mcp.sh takes the skill from the directory it lies in.
cp -R "$KIT/stage/usr/share/goversbx" "$TMP/payload"; mkdir -p "$TMP/h10" "$TMP/bin10"
printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/claude10.log" > "$TMP/bin10/claude"; chmod +x "$TMP/bin10/claude"
out="$(HOME="$TMP/h10" PATH="$TMP/bin10:$PATH" sh "$TMP/payload/register-mcp.sh" 2>&1)"; rc=$?
link="$TMP/h10/.claude/skills/goversbx-network-access"
if [ ! -d /usr/share/goversbx/skills ] && [ "$rc" -eq 0 ] && [ ! -e "$TMP/claude10.log" ] \
   && [ -L "$link" ] && [ -f "$link/SKILL.md" ] && [ "$(readlink "$link")" = "$TMP/payload/skills/goversbx-network-access" ]; then
  pass "S10 register-mcp.sh outside the kit links the skill lying next to it (and registers no endpoint)"
elif [ -d /usr/share/goversbx/skills ]; then
  pass "S10 skipped: this machine has /usr/share/goversbx/skills (it is a goversbx sandbox itself)"
else fail "S10 register-mcp.sh outside the kit" "rc=$rc out=$out link=$(readlink "$link" 2>&1)"; fi

# Epic 0004 slice 2, S1: the git credential helper in a fake home. No system config (Apple's git
# brings osxkeychain there), nothing from the machine's ~/.gitconfig.
REG="$KIT/stage/usr/share/goversbx/register-mcp.sh"
GITLAB_PH="goversbx-gitlab-token-placeholder-v1"
if command -v git >/dev/null 2>&1; then
  export GIT_CONFIG_NOSYSTEM=1 GIT_TERMINAL_PROMPT=0
  helpers() { HOME="$1" git config --global --get-all "credential.$2.helper"; } # $1 = home, $2 = url
  fill() { printf 'url=%s\n\n' "$2" | HOME="$1" git credential fill 2>&1; }  # $1 = home, $2 = url
  mkdir -p "$TMP/h11"
  out="$(HOME="$TMP/h11" sh "$REG" 2>&1)"; rc=$?
  first="$(helpers "$TMP/h11" https://gitlab.com)"
  out2="$(HOME="$TMP/h11" sh "$REG" 2>&1)"; rc2=$?
  answer="$(fill "$TMP/h11" https://gitlab.com/acme/shop.git)"
  # git calls helpers with store/erase too: no output, exit 0.
  store="$(printf 'protocol=https\nhost=gitlab.com\nusername=oauth2\npassword=x\n\n' | HOME="$TMP/h11" git credential approve 2>&1)"; rc_store=$?
  if [ "$rc" -eq 0 ] && [ "$rc2" -eq 0 ] && [ "$(printf '%s\n' "$first" | grep -c .)" -eq 1 ] \
     && [ "$(helpers "$TMP/h11" https://gitlab.com)" = "$first" ] && printf '%s' "$out" | grep -q "git credential helper set for https://gitlab.com" \
     && ! printf '%s' "$out2" | grep -q "git credential helper" \
     && printf '%s\n' "$answer" | grep -qx "username=oauth2" && printf '%s\n' "$answer" | grep -qx "password=$GITLAB_PH" \
     && [ "$rc_store" -eq 0 ] && [ -z "$store" ] && [ ! -e "$TMP/h11/.git-credentials" ]; then
    pass "S1 register-mcp.sh sets exactly one git helper for https://gitlab.com, idempotent; it answers get with oauth2 + placeholder"
  else fail "S1 git helper" "rc=$rc/$rc2 helpers=$(helpers "$TMP/h11" https://gitlab.com) out=$out out2=$out2 answer=$answer store=$store"; fi

  mkdir -p "$TMP/h12"; HOME="$TMP/h12" git config --global credential.https://gitlab.com.helper store
  out="$(HOME="$TMP/h12" sh "$REG" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && [ "$(helpers "$TMP/h12" https://gitlab.com)" = "store" ]; then
    pass "S1 an existing user helper for the URL is kept untouched"
  else fail "S1 existing helper" "rc=$rc helpers=$(helpers "$TMP/h12" https://gitlab.com) out=$out"; fi

  mkdir -p "$TMP/h13"; custom="https://gitlab.example.com:8443/gitlab"
  out="$(HOME="$TMP/h13" GOVERSBX_GITLAB_URL="$custom" sh "$REG" 2>&1)"; rc=$?
  answer="$(fill "$TMP/h13" "$custom/acme/shop.git")"
  if [ "$rc" -eq 0 ] && [ "$(helpers "$TMP/h13" "$custom" | grep -c .)" -eq 1 ] && [ -z "$(helpers "$TMP/h13" https://gitlab.com)" ] \
     && printf '%s\n' "$answer" | grep -qx "password=$GITLAB_PH"; then
    pass "S1 GOVERSBX_GITLAB_URL is respected (port and path), gitlab.com is left alone"
  else fail "S1 custom url" "rc=$rc out=$out answer=$answer"; fi

  mkdir -p "$TMP/h14"
  out="$(HOME="$TMP/h14" GOVERSBX_GITLAB_URL="http://gitlab.example.com" sh "$REG" 2>&1)"; rc=$?
  if [ "$rc" -eq 1 ] && [ ! -e "$TMP/h14/.gitconfig" ] && printf '%s' "$out" | grep -q "not an https://host"; then
    pass "S1 a GOVERSBX_GITLAB_URL that is not https://host[:port][/path] sets nothing and fails"
  else fail "S1 invalid url" "rc=$rc out=$out"; fi
  unset GIT_CONFIG_NOSYSTEM GIT_TERMINAL_PROMPT
else
  pass "S1 skipped: no git on this machine"
fi

# S2: no git - the step is skipped silently and Claude is still set up. PATH holds only what the
# script needs for Claude, so no git can be found.
mkdir -p "$TMP/h15" "$TMP/bin15"
for t in dirname sed mkdir touch mktemp cat rm ln grep; do ln -s "$(command -v "$t")" "$TMP/bin15/$t"; done
printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/claude15.log" > "$TMP/bin15/claude"; chmod +x "$TMP/bin15/claude"
out="$(HOME="$TMP/h15" PATH="$TMP/bin15" "$(command -v sh)" "$REG" 2>&1)"; rc=$?
if [ "$rc" -eq 0 ] && grep -q "<!-- goversbx:start -->" "$TMP/h15/.claude/CLAUDE.md" && printf '%s' "$out" | grep -q "set up for Claude Code" \
   && ! printf '%s' "$out" | grep -qi "git" && [ ! -e "$TMP/h15/.gitconfig" ] && [ ! -e "$TMP/claude15.log" ]; then
  pass "S2 without git the helper step is skipped silently and Claude is still set up (rule written, no claude mcp call)"
else fail "S2 no git" "rc=$rc out=$out claude=$(cat "$TMP/claude15.log" 2>&1)"; fi

# --- spec 0006 slice 1, S8: register-mcp.sh in fake homes -------------------------------------------
# It writes no goversbx endpoint for any agent, removes the `goversbx-network` entry 0.7.0 wrote,
# keeps skill, CLAUDE.md rule and git helper - and points pi, oh-my-pi and agy (which sbx does not
# wire its gateway into) at the sandbox's gateway.
GW="http://mcp-gateway.docker.internal/mcp"
GW_AUTH="Bearer proxy-managed"
OLD_PH="goversbx-sandbox-identity-placeholder-v1"
OLD_URL="http://host.docker.internal:8787/mcp"
skill_linked() { [ -L "$1/goversbx-network-access" ] && [ -f "$1/goversbx-network-access/SKILL.md" ]; } # $1 = skills dir
js=""; if command -v node >/dev/null 2>&1; then js=node; elif command -v bun >/dev/null 2>&1; then js=bun; fi

if [ -n "$js" ] && command -v jq >/dev/null 2>&1 && command -v cmp >/dev/null 2>&1; then
  AGY_RULES=""
  for t in goversbx_setup request_network_access check_network_access_status list_credential_permissions request_credential check_credential_status list_credentials; do
    AGY_RULES="$AGY_RULES,\"mcp(mcp-gateway/$t)\""
  done
  AGY_RULES="${AGY_RULES#,}"
  AGY_ENTRY="{\"serverUrl\":\"$GW\",\"headers\":{\"Authorization\":\"$GW_AUTH\"},\"timeoutSeconds\":150}"

  # A sandbox set up by 0.7.0, every agent there: the old entries go, nothing else does.
  h="$TMP/h30"; mkdir -p "$h/.claude" "$h/.config/opencode" "$h/.pi/agent" "$h/.omp" "$h/.gemini/config" "$h/.gemini/antigravity-cli" "$TMP/bin30"
  printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/claude30.log" > "$TMP/bin30/claude"; chmod +x "$TMP/bin30/claude"
  printf '#!/bin/sh\nexit 0\n' > "$TMP/bin30/agy"; chmod +x "$TMP/bin30/agy"
  printf '{"mcpServers":{"goversbx-network":{"type":"http","url":"%s"},"mcp-gateway":{"type":"http","url":"%s"}}}\n' "$OLD_URL" "$GW" > "$h/.claude.json"
  printf '# mine\n' > "$h/.claude/CLAUDE.md"
  printf '{"mcp":{"goversbx-network":{"type":"remote","url":"%s","enabled":true,"headers":{"X-Goversbx-Sandbox-Name":"%s"}},"other":{"type":"remote","url":"https://o.example/mcp"}},"theme":"x"}\n' "$OLD_URL" "$OLD_PH" > "$h/.config/opencode/opencode.json"
  printf '{"mcpServers":{"goversbx-network":{"url":"%s","exposure":"direct"},"mine":{"url":"https://m.example/mcp"}}}\n' "$OLD_URL" > "$h/.pi/agent/mcp.json"
  printf '{"mcpServers":{"goversbx-network":{"serverUrl":"%s","timeoutSeconds":150},"other":{"serverUrl":"https://other.example/mcp"}},"keep":1}\n' "$OLD_URL" > "$h/.gemini/config/mcp_config.json"
  printf '{"permissions":{"allow":["command(ls)","mcp(goversbx-network/*)"],"deny":["command(rm)"]},"theme":"dark"}\n' > "$h/.gemini/antigravity-cli/settings.json"
  reg30() { HOME="$h" PATH="$TMP/bin30:$PATH" MCP_GATEWAY_URL="$GW" MCP_SENTINEL_TOKEN_NAME=proxy-managed GIT_CONFIG_NOSYSTEM=1 sh "$REG" 2>&1; }
  out="$(reg30)"; rc=$?
  opencode="$(jq -c . "$h/.config/opencode/opencode.json" 2>&1)"
  pi="$(jq -c '[(.mcpServers | keys), .mcpServers.mine, (.mcpServers["mcp-gateway"] | [.url, .headers, .exposure])]' "$h/.pi/agent/mcp.json" 2>&1)"
  omp="$(jq -c '[(. | keys), .mcpServers]' "$h/.omp/agent/mcp.json" 2>&1)"
  agy="$(jq -c . "$h/.gemini/config/mcp_config.json" 2>&1)"
  allow="$(jq -c . "$h/.gemini/antigravity-cli/settings.json" 2>&1)"
  rule="$(cat "$h/.claude/CLAUDE.md")"
  if [ "$rc" -eq 0 ] && [ "$(cat "$TMP/claude30.log" 2>&1)" = "mcp remove goversbx-network --scope user" ] \
     && [ "$opencode" = '{"mcp":{"other":{"type":"remote","url":"https://o.example/mcp"}},"theme":"x"}' ] \
     && [ "$pi" = "[[\"mcp-gateway\",\"mine\"],{\"url\":\"https://m.example/mcp\"},[\"$GW\",{\"Authorization\":\"$GW_AUTH\"},\"direct\"]]" ] \
     && [ "$omp" = "[[\"\$schema\",\"mcpServers\"],{\"mcp-gateway\":{\"type\":\"http\",\"url\":\"$GW\",\"headers\":{\"Authorization\":\"$GW_AUTH\"}}}]" ] \
     && [ "$agy" = "{\"mcpServers\":{\"other\":{\"serverUrl\":\"https://other.example/mcp\"},\"mcp-gateway\":$AGY_ENTRY},\"keep\":1}" ] \
     && [ "$allow" = "{\"permissions\":{\"allow\":[\"command(ls)\",$AGY_RULES],\"deny\":[\"command(rm)\"]},\"theme\":\"dark\"}" ] \
     && ! grep -q -F -e '"goversbx-network"' -e "$OLD_URL" -e "$OLD_PH" "$h/.config/opencode/opencode.json" "$h/.pi/agent/mcp.json" "$h/.omp/agent/mcp.json" "$h/.gemini/config/mcp_config.json"; then
    pass "0006 S8 the old goversbx-network entry is removed for claude, opencode, pi and agy - that entry only; pi, omp and agy get the gateway, claude and opencode nothing"
  else fail "0006 S8 old entries" "rc=$rc claude=$(cat "$TMP/claude30.log" 2>&1) opencode=$opencode pi=$pi omp=$omp agy=$agy allow=$allow out=$out"; fi

  if [ "$(printf '%s\n' "$rule" | sed -n 1p)" = "# mine" ] && printf '%s' "$rule" | grep -q "<!-- goversbx:start -->" \
     && printf '%s' "$rule" | grep -q 'the sandbox.s `mcp-gateway`' && printf '%s' "$rule" | grep -q 'call `goversbx_setup`' \
     && ! printf '%s' "$rule" | grep -q "goversbx-network\` MCP server" \
     && skill_linked "$h/.claude/skills" && skill_linked "$h/.agents/skills" && skill_linked "$h/.omp/agent/skills" && skill_linked "$h/.gemini/config/skills" \
     && { ! command -v git >/dev/null 2>&1 || [ -n "$(HOME="$h" GIT_CONFIG_NOSYSTEM=1 git config --global --get-all credential.https://gitlab.com.helper)" ]; }; then
    pass "0006 S8 skill (every agent), the CLAUDE.md rule (reworded: mcp-gateway, goversbx_setup; the user's text kept) and the git helper are kept"
  else fail "0006 S8 skill, rule, git helper" "rule=$rule out=$out"; fi

  # A rerun changes nothing.
  cp "$h/.claude/CLAUDE.md" "$TMP/rule30"; touch "$TMP/marker30"
  out2="$(reg30)"; rc2=$?
  if [ "$rc2" -eq 0 ] && cmp -s "$h/.claude/CLAUDE.md" "$TMP/rule30" \
     && [ -z "$(find "$h/.config" "$h/.pi" "$h/.omp" "$h/.gemini" -type f -newer "$TMP/marker30")" ]; then
    pass "0006 S8 a rerun rewrites no file"
  else fail "0006 S8 rerun" "rc=$rc2 out=$out2 newer=$(find "$h" -type f -newer "$TMP/marker30")"; fi

  # No gateway known (MCP_GATEWAY_URL unset) and nothing old: no MCP entry, no config file at all.
  h="$TMP/h31"; mkdir -p "$h/.config/opencode" "$h/.pi" "$h/.omp" "$h/.gemini" "$TMP/bin31"
  printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/claude31.log" > "$TMP/bin31/claude"; chmod +x "$TMP/bin31/claude"
  out="$(HOME="$h" PATH="$TMP/bin31:$PATH" GIT_CONFIG_NOSYSTEM=1 sh "$REG" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && [ ! -e "$TMP/claude31.log" ] && [ ! -e "$h/.claude.json" ] && [ ! -e "$h/.config/opencode/opencode.json" ] \
     && [ ! -e "$h/.pi/agent/mcp.json" ] && [ ! -e "$h/.omp/agent/mcp.json" ] && [ ! -e "$h/.gemini/config/mcp_config.json" ] \
     && [ ! -e "$h/.gemini/antigravity-cli" ] && skill_linked "$h/.claude/skills" && skill_linked "$h/.agents/skills" \
     && skill_linked "$h/.omp/agent/skills" && skill_linked "$h/.gemini/config/skills"; then
    pass "0006 S8 fresh homes, no gateway URL: no MCP entry and no config file for any agent; the skill is linked"
  else fail "0006 S8 fresh homes" "rc=$rc out=$out files=$(find "$h" -type f)"; fi

  # An `mcp-gateway` entry that is already there (the user's, or sbx's) is left as it is.
  h="$TMP/h32"; mkdir -p "$h/.pi/agent" "$h/.omp/agent" "$h/.gemini/config"
  printf '{"mcpServers":{"mcp-gateway":{"url":"http://custom/mcp"}}}' > "$h/.pi/agent/mcp.json"
  printf '{\n "mcpServers": {"mcp-gateway": {"type": "http", "url": "http://custom/mcp"}}\n}\n' > "$h/.omp/agent/mcp.json"
  printf '{"mcpServers":{"mcp-gateway":{"serverUrl":"http://custom/mcp"}}}\n' > "$h/.gemini/config/mcp_config.json"
  cp "$h/.pi/agent/mcp.json" "$TMP/pi32"; cp "$h/.omp/agent/mcp.json" "$TMP/omp32"
  out="$(HOME="$h" MCP_GATEWAY_URL="$GW" GIT_CONFIG_NOSYSTEM=1 sh "$REG" 2>&1)"; rc=$?
  if [ "$rc" -eq 0 ] && cmp -s "$h/.pi/agent/mcp.json" "$TMP/pi32" && cmp -s "$h/.omp/agent/mcp.json" "$TMP/omp32" \
     && [ "$(jq -c . "$h/.gemini/config/mcp_config.json")" = '{"mcpServers":{"mcp-gateway":{"serverUrl":"http://custom/mcp"}}}' ]; then
    pass "0006 S8 an existing mcp-gateway entry is never replaced (pi and omp files stay byte-identical)"
  else fail "0006 S8 existing gateway entry" "rc=$rc out=$out pi=$(cat "$h/.pi/agent/mcp.json") omp=$(cat "$h/.omp/agent/mcp.json")"; fi

  # A gateway URL that is not a plain URL is not written anywhere; invalid JSON is never overwritten.
  h="$TMP/h33"; mkdir -p "$h/.pi/agent" "$h/.omp"
  printf '{"mcpServers": {broken\n' > "$h/.pi/agent/mcp.json"
  out_bad="$(HOME="$h" MCP_GATEWAY_URL='http://x/","evil":"1' GIT_CONFIG_NOSYSTEM=1 sh "$REG" 2>&1)"; rc_bad=$?
  no_omp=""; [ -e "$h/.omp/agent/mcp.json" ] || no_omp=1
  out="$(HOME="$h" MCP_GATEWAY_URL="$GW" GIT_CONFIG_NOSYSTEM=1 sh "$REG" 2>&1)"; rc=$?
  if printf '%s' "$out_bad" | grep -q "not a plain http(s) URL" && [ -n "$no_omp" ] \
     && [ "$rc" -eq 1 ] && [ "$(cat "$h/.pi/agent/mcp.json")" = '{"mcpServers": {broken' ] && printf '%s' "$out" | grep -q "failed for: pi" \
     && [ "$(jq -r '.mcpServers["mcp-gateway"].url' "$h/.omp/agent/mcp.json")" = "$GW" ]; then
    pass "0006 S8 an odd MCP_GATEWAY_URL is refused; an invalid pi mcp.json is not overwritten, the step fails loudly and omp is still set up"
  else fail "0006 S8 odd url / invalid json" "rc_bad=$rc_bad out_bad=$out_bad rc=$rc out=$out"; fi

  # --- agy in detail (epic 0009, S1-S3, now with the gateway entry). PATH holds only what the
  # script needs (no git, no other agent unless a case adds one), plus a fake `agy` where agy
  # counts as installed.
  mkdir -p "$TMP/bin20" "$TMP/bin21"
  for t in dirname sed mkdir touch mktemp cat rm ln grep jq cmp; do ln -s "$(command -v "$t")" "$TMP/bin20/$t"; done
  cp -P "$TMP/bin20/"* "$TMP/bin21/"
  printf '#!/bin/sh\nexit 0\n' > "$TMP/bin21/agy"; chmod +x "$TMP/bin21/agy"   # bin21 = bin20 + agy
  agy_reg() { HOME="$1" PATH="$2" MCP_GATEWAY_URL="${3-$GW}" "$(command -v sh)" "$REG" 2>&1; }  # $1 = home, $2 = PATH, $3 = gateway URL ("" = none)
  mcp_of() { jq -c . "$1/.gemini/config/mcp_config.json" 2>&1; }      # $1 = home
  allow_of() { jq -c . "$1/.gemini/antigravity-cli/settings.json" 2>&1; }

  # S1: agy installed, nothing configured yet; a rerun changes nothing.
  h="$TMP/h20"; mkdir -p "$h"
  out="$(agy_reg "$h" "$TMP/bin21")"; rc=$?
  touch "$TMP/agy-marker"
  out2="$(agy_reg "$h" "$TMP/bin21")"; rc2=$?
  if [ "$rc" -eq 0 ] && [ "$rc2" -eq 0 ] && printf '%s' "$out" | grep -q "set up for agy" \
     && [ "$(mcp_of "$h")" = "{\"mcpServers\":{\"mcp-gateway\":$AGY_ENTRY}}" ] \
     && skill_linked "$h/.gemini/config/skills" \
     && [ "$(allow_of "$h")" = "{\"permissions\":{\"allow\":[$AGY_RULES]}}" ] \
     && [ "$(ls -l "$h/.gemini/antigravity-cli/settings.json" | cut -c1-10)" = "-rw-------" ] \
     && [ -z "$(find "$h/.gemini" -type f -newer "$TMP/agy-marker")" ]; then
    pass "S1 agy: mcp_config.json gets exactly the gateway entry, the skill is linked, the goversbx tools are allowed by name (600); a rerun changes nothing"
  else fail "S1 agy fresh" "rc=$rc/$rc2 mcp=$(mcp_of "$h") allow=$(allow_of "$h") out=$out out2=$out2"; fi

  # S2: other servers are kept; no agy on PATH, ~/.gemini alone triggers the step (and S3: no
  # settings file is created without agy).
  h="$TMP/h21"; mkdir -p "$h/.gemini/config"
  printf '{"mcpServers":{"other":{"serverUrl":"https://other.example/mcp"}},"keep":1}\n' > "$h/.gemini/config/mcp_config.json"
  out="$(agy_reg "$h" "$TMP/bin20")"; rc=$?
  if [ "$rc" -eq 0 ] && [ "$(mcp_of "$h")" = "{\"mcpServers\":{\"other\":{\"serverUrl\":\"https://other.example/mcp\"},\"mcp-gateway\":$AGY_ENTRY},\"keep\":1}" ] \
     && [ ! -e "$h/.gemini/antigravity-cli" ]; then
    pass "S2 agy: other servers and keys in mcp_config.json are kept; S3 without agy no settings file is created"
  else fail "S2 agy existing" "rc=$rc mcp=$(mcp_of "$h") out=$out"; fi

  # S2: the 0-byte file a fresh agy login leaves counts as {}; without a gateway it stays as it is.
  h="$TMP/h22"; mkdir -p "$h/.gemini/config"; : > "$h/.gemini/config/mcp_config.json"
  out_none="$(agy_reg "$h" "$TMP/bin20" "")"; rc_none=$?
  size_none="$(wc -c < "$h/.gemini/config/mcp_config.json" | tr -d ' ')"
  out="$(agy_reg "$h" "$TMP/bin20")"; rc=$?
  if [ "$rc_none" -eq 0 ] && [ "$size_none" -eq 0 ] && [ "$rc" -eq 0 ] && [ "$(mcp_of "$h")" = "{\"mcpServers\":{\"mcp-gateway\":$AGY_ENTRY}}" ]; then
    pass "S2 agy: a 0-byte mcp_config.json is left alone without a gateway and treated as {} with one"
  else fail "S2 agy empty file" "rc=$rc_none/$rc size=$size_none mcp=$(mcp_of "$h") out=$out_none $out"; fi

  # S2: invalid JSON is left alone, the agy step fails loudly, Claude is still set up.
  h="$TMP/h23"; mkdir -p "$h/.gemini/config" "$TMP/bin23"; cp -P "$TMP/bin21/"* "$TMP/bin23/"
  printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/claude23.log" > "$TMP/bin23/claude"; chmod +x "$TMP/bin23/claude"
  printf '{"mcpServers": {broken\n' > "$h/.gemini/config/mcp_config.json"
  out="$(agy_reg "$h" "$TMP/bin23")"; rc=$?
  if [ "$rc" -eq 1 ] && [ "$(cat "$h/.gemini/config/mcp_config.json")" = '{"mcpServers": {broken' ] \
     && printf '%s' "$out" | grep -q "mcp_config.json is not valid JSON" && printf '%s' "$out" | grep -q "failed for: agy" \
     && printf '%s' "$out" | grep -q "set up for Claude Code" && grep -q "goversbx:start" "$h/.claude/CLAUDE.md"; then
    pass "S2 agy: an invalid mcp_config.json is not overwritten, the agy step fails loudly, Claude is still set up"
  else fail "S2 agy invalid" "rc=$rc file=$(cat "$h/.gemini/config/mcp_config.json") out=$out"; fi

  # S3: existing settings - other rules and keys kept, the goversbx rules added once (two runs).
  h="$TMP/h24"; mkdir -p "$h/.gemini/antigravity-cli"
  printf '{"permissions":{"allow":["command(ls)"],"deny":["command(rm)"]},"theme":"dark"}\n' > "$h/.gemini/antigravity-cli/settings.json"
  out="$(agy_reg "$h" "$TMP/bin21")"; rc=$?
  out2="$(agy_reg "$h" "$TMP/bin21")"; rc2=$?
  if [ "$rc" -eq 0 ] && [ "$rc2" -eq 0 ] \
     && [ "$(allow_of "$h")" = "{\"permissions\":{\"allow\":[\"command(ls)\",$AGY_RULES],\"deny\":[\"command(rm)\"]},\"theme\":\"dark\"}" ]; then
    pass "S3 agy: existing settings.json keeps its rules and keys, the goversbx rules are added once"
  else fail "S3 agy settings" "rc=$rc/$rc2 allow=$(allow_of "$h") out=$out out2=$out2"; fi

  # S3: an invalid settings.json is left alone and the agy step fails.
  h="$TMP/h25"; mkdir -p "$h/.gemini/antigravity-cli"; printf 'nope\n' > "$h/.gemini/antigravity-cli/settings.json"
  out="$(agy_reg "$h" "$TMP/bin21")"; rc=$?
  if [ "$rc" -eq 1 ] && [ "$(cat "$h/.gemini/antigravity-cli/settings.json")" = "nope" ] \
     && printf '%s' "$out" | grep -q "settings.json is not valid JSON" && [ "$(mcp_of "$h")" = "{\"mcpServers\":{\"mcp-gateway\":$AGY_ENTRY}}" ]; then
    pass "S3 agy: an invalid settings.json is not overwritten and the agy step fails"
  else fail "S3 agy invalid settings" "rc=$rc out=$out"; fi

  # Without jq: said so, the agy step fails, no config written - but only when there is something
  # to write: without a gateway and without an old entry jq is not needed.
  h="$TMP/h26"; mkdir -p "$h/.gemini" "$TMP/bin26"; cp -P "$TMP/bin21/"* "$TMP/bin26/"; rm -f "$TMP/bin26/jq"
  out="$(agy_reg "$h" "$TMP/bin26")"; rc=$?
  out_none="$(agy_reg "$h" "$TMP/bin26" "")"; rc_none=$?
  if [ "$rc" -eq 1 ] && printf '%s' "$out" | grep -q "jq not found" && [ ! -e "$h/.gemini/config/mcp_config.json" ] \
     && [ ! -e "$h/.gemini/antigravity-cli" ] && [ "$rc_none" -eq 0 ] && skill_linked "$h/.gemini/config/skills"; then
    pass "agy without jq: the step says so, fails, and writes no config; with nothing to write it needs no jq"
  else fail "agy no jq" "rc=$rc out=$out rc_none=$rc_none out_none=$out_none"; fi
else
  pass "0006 S8 and agy S1-S3 skipped: no node/bun, jq or cmp on this machine"
fi

if [ "$failures" -gt 0 ]; then
  echo "$failures launcher test(s) failed; daemon log tail:"; tail -20 "$GOVERSBX_STATE_DIR/daemon.log"; exit 1
fi
echo "all launcher tests passed"
