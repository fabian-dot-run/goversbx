#!/usr/bin/env bash
# Spike for epic 0004 (docs/specs/0004-credential-requests/epic.md, slice 0). Run ON THE HOST:
#
#   GITLAB_PROJECT=<group/project> scripts/diagnose-gitlab-credentials.sh
#   GITLAB_PROJECT=<group/project> PUSH=1 scripts/diagnose-gitlab-credentials.sh
#
# Answers, in this order, and prints a summary to paste back:
#   fact 9  how the daemon gets the token `glab` holds (which command prints it, is it accepted)
#   fact 5  can that token create a fine-grained PAT for the user on this GitLab
#           (POST /user/personal_access_tokens with granular_scopes, one project) and revoke it
#   catalog does GitLab name the valid permission ids (error for an unknown one, GraphQL types)
#   fact 3  which header form GitLab accepts for git over HTTPS with that PAT, checked on the host
#           with the real token: Basic (the documented form), Bearer, PRIVATE-TOKEN
#   fact 2  sbx: `secret set-custom --sandbox --host <gitlab> --env GITLAB_TOKEN --value-stdin` on a
#           running sandbox - is GITLAB_TOKEN visible, is the placeholder substituted for the API
#           and for each git header form
#   rotation  a second token under the same placeholder replaces the first live, the first is
#           revoked, the sandbox keeps working (epic decision 8: one token per sandbox)
#
# GITLAB_PROJECT should be a PRIVATE project you can push to (a scratch project is best): on a
# public project an anonymous clone succeeds and the read checks prove nothing. PUSH=1 also pushes
# an empty commit to a branch goversbx-spike-<ts> and deletes that branch again, on the host and
# from the sandbox. The minted token lives for the duration of the run and is revoked at the end
# (its GitLab expiry is tomorrow as a backstop). It is never printed and never put into argv.
#
# Needs: sbx, curl, jq, git >= 2.31; glab unless GITLAB_TOKEN_CMD is set. bash 3.2 compatible.
# Knobs: GITLAB_HOST=gitlab.com, GITLAB_URL=https://$GITLAB_HOST, GITLAB_TOKEN_CMD (a command
#        printing the admin token; default: tried via glab), GITLAB_PERMISSIONS (default
#        read_project,download_code[,push_code]), SBX=sbx, SANDBOX_NAME=goversbx-spike-gl-<ts>,
#        KEEP_SANDBOX=1, SKIP_SBX=1

set -u
SBX="${SBX:-sbx}"
GL_HOST="${GITLAB_HOST:-gitlab.com}"
API="${GITLAB_URL:-https://$GL_HOST}/api/v4"
PROJECT="${GITLAB_PROJECT:-}"
PUSH="${PUSH:-0}"
TS="$(date +%Y%m%d%H%M%S)"
SB="${SANDBOX_NAME:-goversbx-spike-gl-$TS}"
BRANCH="goversbx-spike-$TS"
RUN_DIR="$HOME/.cache/goversbx-e2e/spike-gitlab-$TS"
PLACEHOLDER="goversbx-spike-gitlab-placeholder-$TS"
if [ -n "${GITLAB_PERMISSIONS:-}" ]; then PERMS="$GITLAB_PERMISSIONS"
elif [ "$PUSH" = 1 ]; then PERMS="read_project,download_code,push_code"
else PERMS="read_project,download_code"; fi

ADMIN_TOKEN=""
MINTED=""
MINTED_ID=""
CREATED=0
SECRET_SET=0
SUMMARY=""
mkdir -p "$RUN_DIR"
chmod 700 "$RUN_DIR"

say() { printf '%s\n' "$*"; }
hdr() { printf '\n== %s\n' "$*"; }
result() { # $1 = key, $2 = value
  printf '  %-34s %s\n' "$1" "$2"
  SUMMARY="$SUMMARY$(printf '%-34s %s' "$1" "$2")
"
}
die() { say "ABORT: $*"; exit 1; }

# curl against the GitLab API with a token read from stdin, never from argv.
# $1 = token, $2 = method, $3 = path, $4 = optional JSON body file. Body -> $RUN_DIR/resp, prints code.
api() {
  if [ -n "${4:-}" ]; then
    printf 'Authorization: Bearer %s\n' "$1" | curl -sS -o "$RUN_DIR/resp" -w '%{http_code}' \
      -X "$2" -H @- -H 'Content-Type: application/json' --data @"$4" "$API$3"
  else
    printf 'Authorization: Bearer %s\n' "$1" | curl -sS -o "$RUN_DIR/resp" -w '%{http_code}' \
      -X "$2" -H @- "$API$3"
  fi
}
body() { jq -c 'del(.token)' "$RUN_DIR/resp" 2>/dev/null || head -c 400 "$RUN_DIR/resp"; }

# git on the host with one extra header carried in the environment (GIT_CONFIG_*), not in argv;
# credential helpers are switched off so a keychain entry cannot make a check pass.
host_git() { # $1 = header line, rest = git args
  local h="$1"; shift
  GIT_TERMINAL_PROMPT=0 GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=http.extraHeader GIT_CONFIG_VALUE_0="$h" \
    git -c credential.helper= "$@"
}
header_for() { # $1 = form (basic|bearer|private), $2 = token
  case "$1" in
    basic) printf 'Authorization: Basic %s' "$(printf 'oauth2:%s' "$2" | base64 | tr -d '\n')" ;;
    bearer) printf 'Authorization: Bearer %s' "$2" ;;
    private) printf 'PRIVATE-TOKEN: %s' "$2" ;;
  esac
}

cleanup() {
  hdr "Cleanup"
  if [ -n "$MINTED_ID" ] && [ -n "$ADMIN_TOKEN" ]; then
    code="$(api "$ADMIN_TOKEN" DELETE "/personal_access_tokens/$MINTED_ID")"
    say "revoke minted token $MINTED_ID: HTTP $code"
  fi
  if [ "$SECRET_SET" = 1 ]; then
    "$SBX" secret rm --sandbox "$SB" --placeholder "$PLACEHOLDER" --force >/dev/null 2>&1 \
      && say "removed custom secret" || say "remove manually: $SBX secret rm --sandbox $SB --placeholder $PLACEHOLDER --force"
  fi
  if [ "$CREATED" = 1 ]; then
    if [ "${KEEP_SANDBOX:-0}" = 1 ]; then say "kept sandbox $SB"; else
      "$SBX" rm --force "$SB" >/dev/null 2>&1 && say "removed sandbox $SB" || say "remove manually: $SBX rm --force $SB"
    fi
  fi
  rm -rf "$RUN_DIR/clone" "$RUN_DIR/resp"
  if [ -n "$SUMMARY" ]; then
    hdr "Summary (paste this back)"
    printf '%s' "$SUMMARY"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

hdr "Setup"
[ -n "$PROJECT" ] || die "set GITLAB_PROJECT=<group/project> (a private project you can push to)"
for t in curl jq git; do command -v "$t" >/dev/null 2>&1 || die "missing: $t"; done
[ "${SKIP_SBX:-0}" = 1 ] || command -v "$SBX" >/dev/null 2>&1 || die "missing: $SBX (or SKIP_SBX=1)"
say "gitlab: $GL_HOST, project: $PROJECT, push: $PUSH, permissions: $PERMS"
say "git: $(git --version)"
[ "${SKIP_SBX:-0}" = 1 ] || say "sbx: $("$SBX" version 2>/dev/null | head -1)"

hdr "Fact 9: the admin token from glab"
if [ -n "${GITLAB_TOKEN_CMD:-}" ]; then
  ADMIN_TOKEN="$(sh -c "$GITLAB_TOKEN_CMD" 2>/dev/null | tr -d '\r\n')"
  result "token source" "GITLAB_TOKEN_CMD ($( [ -n "$ADMIN_TOKEN" ] && echo ok || echo empty ))"
else
  command -v glab >/dev/null 2>&1 || die "missing: glab (or set GITLAB_TOKEN_CMD)"
  say "glab: $(glab --version 2>&1 | head -1)"
  say "glab auth status (no token shown):"
  glab auth status --hostname "$GL_HOST" 2>&1 | sed 's/^/    /' | head -12
  for cmd in "glab auth token --hostname $GL_HOST" "glab auth token" "glab config get token --host $GL_HOST"; do
    # an unknown subcommand may print help text with exit 0 - a token is one word
    t="$(sh -c "$cmd" 2>/dev/null | tr -d '\r\n')" || t=""
    case "$t" in *" "*) t="" ;; esac
    if [ -n "$t" ]; then
      result "\`$cmd\`" "prints a token (${#t} chars, prefix ${t%"${t#????}"}...)"
      [ -n "$ADMIN_TOKEN" ] || { ADMIN_TOKEN="$t"; TOKEN_CMD="$cmd"; }
    else
      result "\`$cmd\`" "no token"
    fi
  done
  say "is_oauth2 in glab config: $(glab config get is_oauth2 --host "$GL_HOST" 2>/dev/null || echo '?')"
fi
[ -n "$ADMIN_TOKEN" ] || die "no admin token"
code="$(api "$ADMIN_TOKEN" GET /user)"
if [ "$code" = 401 ] && [ -n "${TOKEN_CMD:-}" ]; then
  say "GET /user: 401 - refreshing through glab (OAuth tokens expire) and reading the token again"
  glab api user >/dev/null 2>&1
  ADMIN_TOKEN="$(sh -c "$TOKEN_CMD" 2>/dev/null | tr -d '\r\n')"
  code="$(api "$ADMIN_TOKEN" GET /user)"
  result "token after glab refresh" "GET /user HTTP $code"
fi
[ "$code" = 200 ] || { result "GET /user with admin token" "HTTP $code $(body)"; die "admin token not accepted"; }
USERNAME="$(jq -r .username "$RUN_DIR/resp")"
result "GET /user with admin token" "200 ($USERNAME)"
code="$(api "$ADMIN_TOKEN" GET /personal_access_tokens/self)"
if [ "$code" = 200 ]; then
  result "admin token type" "personal access token, scopes $(jq -c .scopes "$RUN_DIR/resp")"
else
  result "admin token type" "not a PAT (personal_access_tokens/self HTTP $code) - OAuth?"
fi

hdr "Project"
ENC="$(jq -rn --arg p "$PROJECT" '$p|@uri')"
code="$(api "$ADMIN_TOKEN" GET "/projects/$ENC")"
[ "$code" = 200 ] || die "GET /projects/$PROJECT: HTTP $code $(body)"
PID="$(jq -r .id "$RUN_DIR/resp")"
VIS="$(jq -r .visibility "$RUN_DIR/resp")"
GIT_URL="$(jq -r .http_url_to_repo "$RUN_DIR/resp")"
say "id $PID, visibility $VIS, $GIT_URL"
[ "$VIS" = private ] || say "WARNING: not private - anonymous clone works, the read checks below prove nothing (push still does)"

hdr "Fact 5: mint a fine-grained PAT for one project"
TOMORROW="$(date -u -v+1d +%F 2>/dev/null || date -u -d tomorrow +%F)"
jq -n --arg name "goversbx-spike-$TS" --arg exp "$TOMORROW" --arg perms "$PERMS" --argjson pid "$PID" \
  '{name: $name, description: "goversbx spike, revoked at the end of the run", expires_at: $exp,
    granular_scopes: [{access: "selected_memberships", permissions: ($perms | split(",")), project_ids: [$pid]}]}' \
  >"$RUN_DIR/mint.json"
code="$(api "$ADMIN_TOKEN" POST /user/personal_access_tokens "$RUN_DIR/mint.json")"
if [ "$code" = 201 ]; then
  MINTED="$(jq -r .token "$RUN_DIR/resp")"
  MINTED_ID="$(jq -r .id "$RUN_DIR/resp")"
  result "POST /user/personal_access_tokens" "201, id $MINTED_ID, $(jq -c '{expires_at, granular_scopes}' "$RUN_DIR/resp")"
else
  result "POST /user/personal_access_tokens" "HTTP $code $(body)"
  if [ -n "${TOKEN_CMD:-}" ]; then
    say "retrying through glab api (its own auth handling):"
    out="$(glab api --method POST user/personal_access_tokens --header 'Content-Type: application/json' \
      --input "$RUN_DIR/mint.json" 2>&1)"
    if t="$(printf '%s' "$out" | jq -er .token 2>/dev/null)"; then
      MINTED="$t"; MINTED_ID="$(printf '%s' "$out" | jq -r .id)"
      result "same via glab api" "created, id $MINTED_ID"
    else
      result "same via glab api" "$(printf '%s' "$out" | jq -c 'del(.token)' 2>/dev/null || printf '%s' "$out" | head -c 400)"
    fi
  fi
fi

hdr "Catalog: can the daemon learn the permission ids from GitLab?"
# An unknown id: does the 400 name the valid ones? (Revoked at once if GitLab accepts it.)
jq '.name += "-bogus" | .granular_scopes[0].permissions = ["goversbx_no_such_permission"]' \
  "$RUN_DIR/mint.json" >"$RUN_DIR/bogus.json"
code="$(api "$ADMIN_TOKEN" POST /user/personal_access_tokens "$RUN_DIR/bogus.json")"
if [ "$code" = 201 ]; then
  api "$ADMIN_TOKEN" DELETE "/personal_access_tokens/$(jq -r .id "$RUN_DIR/resp")" >/dev/null
  result "mint with an unknown permission" "ACCEPTED (201, revoked again) - no server-side check"
else
  result "mint with an unknown permission" "HTTP $code $(body | head -c 600)"
fi
# GraphQL catalog (fact 10 of the epic): accessTokenPermissions, at /api/graphql (not under /api/v4).
printf '{"query":"{ accessTokenPermissions { name categoryName resourceName boundaries } }"}' >"$RUN_DIR/catalog.json"
code="$(printf 'Authorization: Bearer %s\n' "$ADMIN_TOKEN" | curl -sS -o "$RUN_DIR/resp" -w '%{http_code}' \
  -X POST -H @- -H 'Content-Type: application/json' --data @"$RUN_DIR/catalog.json" "${API%/v4}/graphql")"
if [ "$code" = 200 ] && jq -e '.data.accessTokenPermissions' "$RUN_DIR/resp" >/dev/null 2>&1; then
  result "GraphQL accessTokenPermissions" "$(jq -r '.data.accessTokenPermissions | "\(length) permissions in \(map(.categoryName) | unique | length) categories"' "$RUN_DIR/resp")"
else
  result "GraphQL accessTokenPermissions" "HTTP $code $(head -c 300 "$RUN_DIR/resp")"
fi

[ -n "$MINTED" ] || die "no fine-grained PAT - fact 5 fails here; the rest needs one"
code="$(api "$MINTED" GET "/projects/$PID")"
result "minted: GET /projects/:id" "HTTP $code"
code="$(api "$MINTED" GET "/projects/$PID/members")"
result "minted: GET /projects/:id/members" "HTTP $code (no read_member permission: expect 403)"

hdr "Fact 3 on the host: which git auth header does GitLab accept with the PAT?"
for form in basic bearer private; do
  h="$(header_for "$form" "$MINTED")"
  if host_git "$h" ls-remote --heads "$GIT_URL" >/dev/null 2>"$RUN_DIR/git.err"; then r=ok
  else r="fail ($(tail -1 "$RUN_DIR/git.err"))"; fi
  result "host ls-remote, $form" "$r"
  if [ "$PUSH" = 1 ]; then
    rm -rf "$RUN_DIR/clone"
    if host_git "$h" clone -q --depth 1 "$GIT_URL" "$RUN_DIR/clone" 2>"$RUN_DIR/git.err" \
      && git -C "$RUN_DIR/clone" -c user.name=goversbx-spike -c user.email=spike@invalid commit -q --allow-empty -m "goversbx spike" \
      && (cd "$RUN_DIR/clone" && host_git "$h" push -q origin "HEAD:refs/heads/$BRANCH-$form") 2>"$RUN_DIR/git.err"; then
      (cd "$RUN_DIR/clone" && host_git "$h" push -q origin --delete "$BRANCH-$form") 2>/dev/null
      result "host push, $form" ok
    else
      result "host push, $form" "fail ($(tail -1 "$RUN_DIR/git.err"))"
    fi
  fi
done

[ "${SKIP_SBX:-0}" = 1 ] && { say "SKIP_SBX=1 - no sandbox part"; exit 0; }

hdr "Fact 2: sandbox-scoped custom secret on a running sandbox"
"$SBX" create --name "$SB" shell >"$RUN_DIR/create.log" 2>&1 || { cat "$RUN_DIR/create.log"; die "sbx create failed"; }
CREATED=1
say "sandbox $SB created"
"$SBX" policy allow network "$GL_HOST" --sandbox "$SB" >/dev/null 2>&1 || say "WARNING: policy allow $GL_HOST failed"
in_sb() { "$SBX" exec -e "P=$PLACEHOLDER" -e "URL=$GIT_URL" -e "API=$API" -e "PID=$PID" -e "BRANCH=$BRANCH" "$SB" sh -c "$1" 2>&1; }
say "git in sandbox: $(in_sb 'git --version 2>&1 || echo missing')"
say "env before: GITLAB_TOKEN=$(in_sb 'echo ${GITLAB_TOKEN-<unset>}')"
if printf '%s' "$MINTED" | "$SBX" secret set-custom --sandbox "$SB" --host "$GL_HOST" --env GITLAB_TOKEN \
  --placeholder "$PLACEHOLDER" --value-stdin --no-input >"$RUN_DIR/secret.log" 2>&1; then
  SECRET_SET=1
  result "set-custom on running sandbox" ok
else
  result "set-custom on running sandbox" "fail: $(tail -1 "$RUN_DIR/secret.log")"
  die "no secret, no sandbox checks"
fi
sleep 3
env_after="$(in_sb 'echo ${GITLAB_TOKEN-<unset>}')"
case "$env_after" in
  "$PLACEHOLDER") result "GITLAB_TOKEN in a new sbx exec" "the placeholder" ;;
  "<unset>") result "GITLAB_TOKEN in a new sbx exec" "unset (env does not reach a running sandbox)" ;;
  *) result "GITLAB_TOKEN in a new sbx exec" "something else (${#env_after} chars) - NOT the placeholder" ;;
esac

hdr "Fact 3 in the sandbox: is the placeholder substituted?"
result "sandbox API, Bearer" "HTTP $(in_sb 'curl -sS -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $P" "$API/projects/$PID"')"
result "sandbox API, PRIVATE-TOKEN" "HTTP $(in_sb 'curl -sS -o /dev/null -w "%{http_code}" -H "PRIVATE-TOKEN: $P" "$API/projects/$PID"')"
for form in basic bearer private; do
  h="$(header_for "$form" "$PLACEHOLDER")"
  r="$(in_sb "GIT_TERMINAL_PROMPT=0 git -c credential.helper= -c http.extraHeader='$h' ls-remote --heads \"\$URL\" >/dev/null 2>/tmp/e && echo ok || echo \"fail (\$(tail -1 /tmp/e))\"")"
  result "sandbox ls-remote, $form" "$r"
  if [ "$PUSH" = 1 ]; then
    r="$(in_sb "set -e; rm -rf /tmp/spike; export GIT_TERMINAL_PROMPT=0
      git -c credential.helper= -c http.extraHeader='$h' clone -q --depth 1 \"\$URL\" /tmp/spike 2>/tmp/e
      cd /tmp/spike; git -c user.name=goversbx-spike -c user.email=spike@invalid commit -q --allow-empty -m 'goversbx spike'
      git -c credential.helper= -c http.extraHeader='$h' push -q origin \"HEAD:refs/heads/\$BRANCH-sb-$form\" 2>/tmp/e
      git -c credential.helper= -c http.extraHeader='$h' push -q origin --delete \"\$BRANCH-sb-$form\" 2>/dev/null || true
      echo ok" || echo "fail ($(in_sb 'tail -1 /tmp/e'))")"
    result "sandbox push, $form" "$(printf '%s' "$r" | tail -1)"
  fi
done
say
say "Expected if fact 3 holds: basic fails in the sandbox (placeholder inside base64), bearer/private"
say "work in the sandbox only where they also worked on the host."

hdr "Rotation: new token under the same placeholder, then revoke the old one"
# Epic decision 8: more rights = a new token for the whole scope, the old one revoked. Same
# permissions here - what matters is whether the proxy uses the new value once the old is gone.
jq '.name += "-gen2"' "$RUN_DIR/mint.json" >"$RUN_DIR/mint2.json"
code="$(api "$ADMIN_TOKEN" POST /user/personal_access_tokens "$RUN_DIR/mint2.json")"
if [ "$code" != 201 ]; then
  result "rotation: mint generation 2" "HTTP $code $(body)"
  exit 0
fi
OLD_ID="$MINTED_ID"; OLD="$MINTED"
MINTED="$(jq -r .token "$RUN_DIR/resp")"; MINTED_ID="$(jq -r .id "$RUN_DIR/resp")"
if printf '%s' "$MINTED" | "$SBX" secret set-custom --sandbox "$SB" --host "$GL_HOST" --env GITLAB_TOKEN \
  --placeholder "$PLACEHOLDER" --value-stdin --no-input >"$RUN_DIR/secret.log" 2>&1; then
  result "rotation: set-custom, same placeholder" ok
else
  result "rotation: set-custom, same placeholder" "fail: $(tail -1 "$RUN_DIR/secret.log")"
fi
sleep 3
result "rotation: sandbox API before revoke" "HTTP $(in_sb 'curl -sS -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $P" "$API/projects/$PID"')"
code="$(api "$ADMIN_TOKEN" DELETE "/personal_access_tokens/$OLD_ID")"
result "rotation: revoke generation 1" "HTTP $code"
result "rotation: old token from the host" "HTTP $(api "$OLD" GET "/projects/$PID") (expect 401)"
sleep 3
result "rotation: sandbox API after revoke" "HTTP $(in_sb 'curl -sS -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $P" "$API/projects/$PID"') (200 = the new value is in use)"
say "env after rotation: GITLAB_TOKEN=$(in_sb 'echo ${GITLAB_TOKEN-<unset>}' | sed "s/$PLACEHOLDER/<the placeholder>/")"
