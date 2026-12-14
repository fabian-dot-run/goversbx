# Slice 2: git over HTTPS without hand-built headers

Status: accepted (2026-11-24, P1-P5 as proposed); M1-M3 measured by the e2e S4 on the host, green
2026-12-14 (`GitLabCredentialTest`, second run - see `docs/status.md`) · Epic: [`epic.md`](epic.md)
(fact 3, "Git over HTTPS") · Ships with: 0.7.0 (together with slice 1)

## Problem

After slice 1 git works with a granted credential, but only if the agent builds the auth itself:
`git -c http.extraHeader="Authorization: Basic $(printf 'oauth2:%s' <placeholder> | base64)" ...`
or a URL with `oauth2:<placeholder>@`. Agents get this wrong, and a URL with credentials ends up in
`.git/config` of the workspace - which is the user's checkout on the host. A plain
`git clone https://gitlab.com/acme/shop.git` / `git push` should just work once the sandbox holds
`download_code` / `push_code`.

Also seen in slice 1: the tool answers build the API URL as `https://<instanceHost>/api/v4`,
which is wrong for an instance on another port or path (only visible with a test override today).

## Scope

1. A git credential for the GitLab instance inside the sandbox, answering username `oauth2` and the
   provider's placeholder as password. git builds the Basic header itself; the sbx proxy
   substitutes inside Basic (epic fact 3, measured in the spike).
2. The answers of the credential tools carry the instance's real API URL (`ProviderView` /
   `CredentialView` gain `apiUrl`), not a URL guessed from the host.
3. The skill's git paragraph shrinks to "use plain https git URLs".

### To measure before acceptance (M1-M3)

| # | Question | How |
|---|---|---|
| M1 | A credential helper set in the sandbox (`git config --global credential.https://gitlab.com.helper '!f() { echo username=oauth2; echo password=<placeholder>; }; f'`) - do `git ls-remote`/`clone`/`push` to a private project work through the proxy with a granted token? | real sbx sandbox + the scratch project |
| M2 | Without a grant, or for a **public** project: does the helper break anything (git only asks for credentials after a 401, so a public clone should stay anonymous)? What does the agent see without a grant - a clear 401/403? | same |
| M3 | Does sbx itself configure git credentials for gitlab.com in some workloads (a built-in `gitlab` service secret, a global helper), and which one wins? | `git config --show-origin --get-all credential.helper` in claude, shell, opencode sandboxes |

## Contract (proposal)

- **Where the helper comes from (P1):** the kit's `register-mcp.sh` (install + startup hook, both
  add-only) sets it once per sandbox with `git config --global` for the instance URL, if `git` is
  installed and no helper for that URL exists yet. The instance comes from a new kit arg
  `gitlabUrl` (default `https://gitlab.com`, exported as `GOVERSBX_GITLAB_URL` inside the
  sandbox). The placeholder is the fixed literal `goversbx-gitlab-token-placeholder-v1`.
- `goversbx upgrade --exec` gets the same through the copied script.
- **Answers:** the Approved / `list_credentials` text names the API URL from the provider and says
  "git over HTTPS works with plain https URLs of <instance>".
- **Skill:** "git: use plain `https://<instance>/<path>.git` URLs; never put the placeholder into a
  remote URL" replaces the header recipe.

### Not in this slice

- glab inside the sandbox (`GITLAB_TOKEN` export, slice-1 P2 stays).
- SSH remotes (the proxy only sees HTTPS).
- Other providers.

## Scenarios

| # | Scenario | Level |
|---|---|---|
| S1 | `register-mcp.sh` in a fake home with `git` on PATH: sets exactly one helper for `https://gitlab.com`, idempotent on a rerun, keeps an existing user helper for that URL untouched, respects `GOVERSBX_GITLAB_URL` | `launcher` (fake home, like slice 2 of epic 0003) |
| S2 | Without `git`: the script skips the step silently and still registers the MCP endpoint | `launcher` |
| S3 | The credential tools' answers carry the provider's API URL (with port and path when the instance has them) | `contract` |
| S4 | Real sbx + gitlab.com: a sandbox with the kit, `download_code` granted → `git clone https://gitlab.com/<scratch>.git` works without any `-c`; `push_code` granted → `git push` works; without a grant → git fails with an auth error and no prompt | `e2e` (opt-in `GOVERSBX_E2E_GITLAB_PROJECT`, extends `GitLabCredentialTest`) |

## Decisions (user, 2026-11-24)

All five proposals accepted as written. 0.7.0 ships slices 1 and 2 together, and the two
security-review findings slice 1 left for slice 3 (recreated sandbox inheriting a credential,
failed revokes not persisted) are fixed before that release.

## Proposals as accepted

1. **P1 - the kit sets the helper** (static, works for stopped sandboxes and before any grant).
   Alternative: the daemon runs `sbx exec <sandbox> git config ...` at the first approval - works for
   any instance without a kit arg, but needs a running sandbox and reaches into it from outside.
2. **P2 - kit arg `gitlabUrl`** (default `https://gitlab.com`) for other instances, set like
   `daemonPort` (`--kit-arg goversbx.gitlabUrl=...`).
3. **P3 - only when no helper for that URL exists** (never override what the user or sbx set; M3).
4. **P4 - `apiUrl` in the views** instead of deriving it from the host.
5. **P5 - ships with 0.7.0** together with slice 1.
