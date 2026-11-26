#!/usr/bin/env bash
# Measurements M1-M5 of epic 0004 slice 1 (docs/specs/0004-credential-requests/slice-1.md).
# Run ON THE HOST:
#
#   GITLAB_PROJECT=<group/project> [GITLAB_GROUP=<group>] scripts/diagnose-glab-token.sh
#
#   M1  which GitLab instance glab uses by default
#   M2  the OAuth token from `glab config get token`: expiry, and whether `glab api user` refreshes
#       it and writes the new one back. Run once now and once more after more than 2 h without any
#       glab use - the second run is the one that shows a refresh.
#   M3  whether `glab auth status --show-token` prints the same token (a way out if the token lives
#       in the keyring, where `config get token` may print nothing)
#   M4  (GITLAB_GROUP set) a fine-grained PAT with a group scope and download_code/push_code: is it
#       created, and does git and the API work with it for a project in that group?
#   M5  status codes and error bodies of the calls slice 1 makes, with the token over HTTP
#
# Tokens are never printed: only their length and a short hash. Every token this script creates is
# revoked before it ends (GitLab expiry tomorrow as a backstop). Paste the summary back.
# Needs: glab, curl, jq, git >= 2.31, shasum or sha256sum. bash 3.2 compatible.

set -u
PROJECT="${GITLAB_PROJECT:-}"
GROUP="${GITLAB_GROUP:-}"
TS="$(date +%Y%m%d%H%M%S)"
RUN_DIR="$HOME/.cache/goversbx-e2e/glab-token-$TS"
CREATED_IDS=""
SUMMARY=""
TOKEN=""
mkdir -p "$RUN_DIR"
chmod 700 "$RUN_DIR"

say() { printf '%s\n' "$*"; }
hdr() { printf '\n== %s\n' "$*"; }
result() {
  printf '  %-40s %s\n' "$1" "$2"
  SUMMARY="$SUMMARY$(printf '%-40s %s' "$1" "$2")
"
}
die() { say "ABORT: $*"; exit 1; }
fingerprint() { # never the token itself
  [ -n "$1" ] || { printf 'empty'; return; }
  printf '%s chars, sha %s' "${#1}" "$(printf '%s' "$1" | { shasum -a 256 2>/dev/null || sha256sum; } | cut -c1-10)"
}
# $1 token, $2 method, $3 URL, $4 optional JSON body file -> body in $RUN_DIR/resp, prints the code
call() {
  if [ -n "${4:-}" ]; then
    printf 'Authorization: Bearer %s\n' "$1" | curl -sS -o "$RUN_DIR/resp" -w '%{http_code}' \
      -X "$2" -H @- -H 'Content-Type: application/json' --data @"$4" "$3"
  else
    printf 'Authorization: Bearer %s\n' "$1" | curl -sS -o "$RUN_DIR/resp" -w '%{http_code}' -X "$2" -H @- "$3"
  fi
}
body() { jq -c 'del(.token)' "$RUN_DIR/resp" 2>/dev/null || head -c 300 "$RUN_DIR/resp"; }
mint() { # $1 body file -> sets MINT_CODE, MINTED, MINTED_ID (no subshell: call it directly)
  MINT_CODE="$(call "$TOKEN" POST "$API/user/personal_access_tokens" "$1")"
  MINTED=""; MINTED_ID=""
  if [ "$MINT_CODE" = 201 ]; then
    MINTED="$(jq -r .token "$RUN_DIR/resp")"; MINTED_ID="$(jq -r .id "$RUN_DIR/resp")"
    CREATED_IDS="$CREATED_IDS $MINTED_ID"
  fi
}

cleanup() {
  for id in $CREATED_IDS; do
    [ -n "$TOKEN" ] && say "revoke token $id: HTTP $(call "$TOKEN" DELETE "$API/personal_access_tokens/$id")"
  done
  rm -f "$RUN_DIR/resp"
  [ -n "$SUMMARY" ] && { hdr "Summary (paste this back)"; printf '%s' "$SUMMARY"; }
}
trap cleanup EXIT
trap 'exit 130' INT TERM

hdr "Setup"
[ -n "$PROJECT" ] || die "set GITLAB_PROJECT=<group/project> (the scratch project of the spike)"
for t in glab curl jq git; do command -v "$t" >/dev/null 2>&1 || die "missing: $t"; done
say "$(glab --version 2>&1 | head -1); $(git --version)"

hdr "M1: default instance"
HOST="$(glab config get host 2>/dev/null | tr -d '\r\n')"
result "glab config get host" "${HOST:-<empty>}"
say "  hosts glab knows (glab auth status):"
glab auth status 2>&1 | grep -E '^[^ ✓!x]' | sed 's/^/    /' | head -10
HOST="${GITLAB_HOST:-${HOST:-gitlab.com}}"
BASE="${GITLAB_URL:-https://$HOST}"   # GITLAB_URL: test override only
API="$BASE/api/v4"
say "  using $HOST"

hdr "M2: the OAuth token and its refresh"
TOKEN="$(glab config get token --host "$HOST" 2>/dev/null | tr -d '\r\n')"
result "config get token (before)" "$(fingerprint "$TOKEN")"
result "is_oauth2" "$(glab config get is_oauth2 --host "$HOST" 2>/dev/null || echo '?')"
result "oauth2_expiry_date (before)" "$(glab config get oauth2_expiry_date --host "$HOST" 2>/dev/null || echo '?')"
say "  now (UTC): $(date -u +%Y-%m-%dT%H:%M:%SZ)"
code=000; [ -n "$TOKEN" ] && code="$(call "$TOKEN" GET "$API/user")"
result "GET /user with it (before)" "HTTP $code"
glab api user --hostname "$HOST" >/dev/null 2>"$RUN_DIR/glab.err"
result "glab api user --hostname" "exit $? $(head -c 200 "$RUN_DIR/glab.err" | tr '\n' ' ')"
AFTER="$(glab config get token --host "$HOST" 2>/dev/null | tr -d '\r\n')"
if [ "$AFTER" = "$TOKEN" ]; then changed="unchanged"; else changed="CHANGED"; fi
result "config get token (after)" "$(fingerprint "$AFTER") - $changed"
result "oauth2_expiry_date (after)" "$(glab config get oauth2_expiry_date --host "$HOST" 2>/dev/null || echo '?')"
TOKEN="$AFTER"
[ -n "$TOKEN" ] || die "no token from glab config get token - see M3"
code="$(call "$TOKEN" GET "$API/user")"
result "GET /user with it (after)" "HTTP $code"
[ "$code" = 200 ] || die "the token is not accepted"

hdr "M3: auth status --show-token"
shown="$(glab auth status --hostname "$HOST" --show-token 2>&1 | sed -n 's/.*[Tt]oken[^:]*: *\([^ ]*\).*/\1/p' | grep -v '^\*' | head -1)"
if [ -z "$shown" ]; then result "auth status --show-token" "prints no token"
elif [ "$shown" = "$TOKEN" ]; then result "auth status --show-token" "prints the same token"
else result "auth status --show-token" "prints a different value ($(fingerprint "$shown"))"; fi

hdr "M5: the calls of slice 1, with the token over HTTP"
ENC="$(jq -rn --arg p "$PROJECT" '$p|@uri')"
code="$(call "$TOKEN" GET "$API/projects/$ENC")"
PID="$(jq -r .id "$RUN_DIR/resp" 2>/dev/null)"
GIT_URL="$(jq -r .http_url_to_repo "$RUN_DIR/resp" 2>/dev/null)"
result "GET /projects/<path>" "HTTP $code, id $PID"
result "GET /projects/<missing>" "HTTP $(call "$TOKEN" GET "$API/projects/goversbx-no-such%2Fproject-$TS") $(body)"
result "GET /groups/<missing>" "HTTP $(call "$TOKEN" GET "$API/groups/goversbx-no-such-group-$TS") $(body)"
printf '{"query":"{ accessTokenPermissions { name } }"}' >"$RUN_DIR/catalog.json"
code="$(call "$TOKEN" POST "$BASE/api/graphql" "$RUN_DIR/catalog.json")"
result "POST /api/graphql accessTokenPermissions" "HTTP $code, $(jq -r '.data.accessTokenPermissions | length' "$RUN_DIR/resp" 2>/dev/null) permissions"
TOMORROW="$(date -u -v+1d +%F 2>/dev/null || date -u -d tomorrow +%F)"
YESTERDAY="$(date -u -v-1d +%F 2>/dev/null || date -u -d yesterday +%F)"
mintbody() { # $1 name, $2 expires, $3 perms csv, $4 "project"|"group", $5 id
  jq -n --arg n "$1" --arg e "$2" --arg p "$3" --arg k "$4" --argjson id "$5" \
    '{name: $n, expires_at: $e, granular_scopes: [{access: "selected_memberships", permissions: ($p | split(","))}
      + (if $k == "group" then {group_ids: [$id]} else {project_ids: [$id]} end)]}'
}
mintbody "goversbx-m5-past-$TS" "$YESTERDAY" read_project project "$PID" >"$RUN_DIR/past.json"
mint "$RUN_DIR/past.json"
result "mint with expires_at in the past" "HTTP $MINT_CODE $(body)"
mintbody "goversbx-m5-$TS" "$TOMORROW" read_project project "$PID" >"$RUN_DIR/ok.json"
mint "$RUN_DIR/ok.json"
result "mint (project, read_project)" "HTTP $MINT_CODE"
if [ -n "$MINTED_ID" ]; then
  id="$MINTED_ID"
  result "DELETE /personal_access_tokens/:id" "HTTP $(call "$TOKEN" DELETE "$API/personal_access_tokens/$id")"
  result "DELETE the same id again" "HTTP $(call "$TOKEN" DELETE "$API/personal_access_tokens/$id") $(body)"
  CREATED_IDS="$(printf '%s' "$CREATED_IDS" | sed "s/ $id//")"
fi

if [ -n "$GROUP" ]; then
  hdr "M4: a group-scoped token"
  GENC="$(jq -rn --arg p "$GROUP" '$p|@uri')"
  code="$(call "$TOKEN" GET "$API/groups/$GENC")"
  GID="$(jq -r .id "$RUN_DIR/resp" 2>/dev/null)"
  result "GET /groups/<path>" "HTTP $code, id $GID"
  code="$(call "$TOKEN" GET "$API/groups/$GID/projects?include_subgroups=true&per_page=1")"
  GPID="$(jq -r '.[0].id // empty' "$RUN_DIR/resp" 2>/dev/null)"
  GURL="$(jq -r '.[0].http_url_to_repo // empty' "$RUN_DIR/resp" 2>/dev/null)"
  result "a project in the group" "${GPID:-none} ${GURL:-}"
  mintbody "goversbx-m4-$TS" "$TOMORROW" read_project,download_code,push_code group "$GID" >"$RUN_DIR/group.json"
  mint "$RUN_DIR/group.json"
  if [ -n "$MINTED" ]; then r="HTTP $MINT_CODE"; else r="HTTP $MINT_CODE $(body)"; fi
  result "mint (group, read_project/download_code/push_code)" "$r"
  if [ -n "$MINTED" ] && [ -n "$GPID" ]; then
    result "group token: GET /projects/:id" "HTTP $(call "$MINTED" GET "$API/projects/$GPID")"
    h="Authorization: Basic $(printf 'oauth2:%s' "$MINTED" | base64 | tr -d '\n')"
    if GIT_TERMINAL_PROMPT=0 GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=http.extraHeader GIT_CONFIG_VALUE_0="$h" \
      git -c credential.helper= ls-remote --heads "$GURL" >/dev/null 2>"$RUN_DIR/git.err"; then
      result "group token: git ls-remote" ok
    else
      result "group token: git ls-remote" "fail ($(tail -1 "$RUN_DIR/git.err"))"
    fi
  fi
else
  say
  say "M4 skipped - set GITLAB_GROUP=<group> (a scratch group with at least one project) to run it"
fi
