#!/usr/bin/env bash
# Turns a merged PR's unresolved review-bot threads into GitHub issues (#1202 option a, #1362).
#   scripts/ci/review-bridge.sh --pr <number> [--write] [--max-issues <n>]
#   GH_TOKEN (issues:write, pull-requests:read), GH_REPO (owner/name) required; dry run unless --write.
#
# What is published: one issue per UNRESOLVED thread whose first comment is by an allow-listed
# review bot. Resolved threads, human threads and nitpick-severity threads are not published.
# An outdated thread (its code changed after the comment) is published with a note, because
# its finding may still apply. Threads that look security-flavoured are NEVER written to an issue:
# they are counted in the summary and nothing else. Detection is by keyword and path, and it is
# deliberately broad (fail closed): a false positive costs one unpublished finding, which is
# counted; a false negative would mirror a possible vulnerability into a public issue.
#
# Bot text is untrusted data. It is written only as a quoted block, with `@` followed by a zero-width
# space (no mention, no chat command), HTML comment markers neutralised so it cannot forge a
# marker, the vendor's name removed, and a length cap. The issue title is fixed text and never
# carries bot text. The written body never names the review vendor.
#
# Dedup: the first line of each issue body is `<!-- review-thread:<node id> -->`. An existing
# issue with that marker (open or closed) is left alone, so reruns and double merges are no-ops.
# This script reads JSON and writes issues. It never checks out, builds or runs PR code.
set -euo pipefail

BOT_LOGINS='["coderabbitai","coderabbitai[bot]","sourcery-ai","sourcery-ai[bot]"]'
LABEL="from-review"
MARKER_RE='^<!-- review-thread:[A-Za-z0-9_=-]+ -->$'
# Broad on purpose (fail closed): see the header.
SECURITY_RE='secur|vulnerab|\bcve-|\bcwe-|injection|\bxss\b|ssrf|csrf|exploit|secret|credential|password|passwd|api.?key|token|\bauth|sanitiz|traversal|privilege|leak|crypt|keystore|signing|\bssl\b|\btls\b|unsafe|deserial|permission|overflow|\brce\b|\bdos\b|xxe|redirect|cookie|cors|session|jwt|oauth'
SECURITY_PATH_RE='\.github/|scripts/release|fastlane/|supabase/|keystore|secret|auth|signing|credential|crypto'
MAX_BODY_CHARS=4000
# shellcheck disable=SC2016 # literal GraphQL/jq text, not shell expansion
QUERY='query($owner: String!, $name: String!, $number: Int!, $cursor: String) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $number) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes {
          id isResolved isOutdated path line
          comments(first: 1) { totalCount nodes { author { login } body } }
        }
      }
    }
  }
}'

pr=""
write=false
max_issues=10
while [ $# -gt 0 ]; do
  case "$1" in
    --pr) pr="${2:-}"; shift 2 ;;
    --write) write=true; shift ;;
    --max-issues) max_issues="${2:-}"; shift 2 ;;
    *) echo "::error::unknown argument: $1" >&2; exit 2 ;;
  esac
done

: "${GH_TOKEN:?GH_TOKEN is required}" "${GH_REPO:?GH_REPO is required}"
case "$pr" in '' | *[!0-9]*) echo "::error::--pr must be a number" >&2; exit 2 ;; esac
case "$max_issues" in '' | *[!0-9]*) echo "::error::--max-issues must be a number" >&2; exit 2 ;; esac
owner="${GH_REPO%%/*}"
name="${GH_REPO#*/}"
mode=$([ "$write" = true ] && echo write || echo dry-run)

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
threads="$work/threads.jsonl"
existing="$work/existing-markers.txt"
: >"$threads"

# 0. Only a merged PR from this repository is bridged, by hand as much as automatically: a manual
# run names any PR number, so the PR itself is checked before a thread is read or an issue written.
merged="$(gh pr view "$pr" --repo "$GH_REPO" --json mergedAt --jq '.mergedAt != null')"
cross="$(gh pr view "$pr" --repo "$GH_REPO" --json isCrossRepository --jq '.isCrossRepository')"
if [ "$merged" != true ] || [ "$cross" != false ]; then
  echo "::error::PR #$pr is not a merged PR from this repository (merged=$merged, cross-repository=$cross); nothing was read or written" >&2
  exit 1
fi

# 1. Every review thread of the PR, all pages. A failed call fails the run (no partial read).
# The loop ends only on a page without hasNextPage, and every continuation must name a new cursor:
# a missing, null or repeated endCursor fails at once, and max_pages bounds the rest (a cycle of
# cursors could otherwise repeat forever). Standalone runs have no workflow timeout to stop them.
max_pages=50
cursor=""
page_no=0
while :; do
  page_no=$((page_no + 1))
  if [ "$page_no" -gt "$max_pages" ]; then
    echo "::error::more than $max_pages pages of review threads; refusing to continue, nothing was written" >&2
    exit 1
  fi
  if [ -z "$cursor" ]; then cursor_arg=(-F cursor=null); else cursor_arg=(-f "cursor=$cursor"); fi
  page="$(gh api graphql -f query="$QUERY" -F owner="$owner" -F name="$name" -F number="$pr" "${cursor_arg[@]}")"
  jq -c '.data.repository.pullRequest.reviewThreads.nodes[]' <<<"$page" >>"$threads"
  if [ "$(jq -r '.data.repository.pullRequest.reviewThreads.pageInfo.hasNextPage' <<<"$page")" != "true" ]; then
    break
  fi
  next="$(jq -r '.data.repository.pullRequest.reviewThreads.pageInfo.endCursor // ""' <<<"$page")"
  if [ -z "$next" ] || [ "$next" = "$cursor" ]; then
    echo "::error::review thread pagination stalled after page $page_no: the next cursor is missing or unchanged; nothing was written" >&2
    exit 1
  fi
  cursor="$next"
done

# 2. Markers of the issues already opened, whatever their labels or state: triage may have removed
# the from-review label, and a label filter would then miss the marker and open a duplicate. A listing
# that hits the cap could hide a marker, so it fails.
list_cap=5000
gh issue list --repo "$GH_REPO" --state all --limit "$list_cap" --json body \
  --jq '.[] | .body // "" | split("\n")[0]' >"$work/first-lines.txt"
if [ "$(wc -l <"$work/first-lines.txt")" -ge "$list_cap" ]; then
  echo "::error::more than $list_cap issues in the repository; dedup cannot be trusted" >&2
  exit 1
fi
grep -E "$MARKER_RE" "$work/first-lines.txt" >"$existing" || true

# 3. Classify each thread. Category first, then the publishable fields.
# shellcheck disable=SC2016 # literal GraphQL/jq text, not shell expansion
classify='
  # Both review vendors, with their bot logins (coderabbitai, sourcery-ai): never written to an issue.
  def vendor: gsub("(?i)(coderabbit|sourcery)([-_]?ai)?"; "[review-bot]");
  def neutral:
    vendor
    | gsub("@"; "@\u200b")
    | gsub("<!--"; "&lt;!--")
    | gsub("-->"; "--&gt;")
    | .[0:'"$MAX_BODY_CHARS"'];
  . as $t
  | ($t.comments.nodes[0] // {}) as $c
  | (($c.body // "")) as $body
  | ($c.author.login // "") as $login
  | (if $t.isResolved then "resolved"
     elif ($bots | index($login)) == null then "not-bot"
     elif (($body + " " + ($t.path // "")) | test($sec; "i"))
       or (($t.path // "") | test($secpath; "i")) then "security"
     elif ($body[0:300] | test("nitpick"; "i")) then "nitpick"
     else "publish" end) as $cat
  | {
      cat: $cat,
      id: $t.id,
      path: (($t.path // "") | gsub("@"; "@\u200b") | vendor),
      line: ($t.line // null),
      outdated: $t.isOutdated,
      replies: (($t.comments.totalCount // 1) - 1),
      body: ($body | neutral)
    }'
jq -c --argjson bots "$BOT_LOGINS" --arg sec "$SECURITY_RE" --arg secpath "$SECURITY_PATH_RE" \
  "$classify" "$threads" >"$work/classified.jsonl"

n_total=$(wc -l <"$threads" | tr -d ' ')
n_resolved=$(jq -c 'select(.cat == "resolved")' "$work/classified.jsonl" | wc -l | tr -d ' ')
n_notbot=$(jq -c 'select(.cat == "not-bot")' "$work/classified.jsonl" | wc -l | tr -d ' ')
n_security=$(jq -c 'select(.cat == "security")' "$work/classified.jsonl" | wc -l | tr -d ' ')
n_nitpick=$(jq -c 'select(.cat == "nitpick")' "$work/classified.jsonl" | wc -l | tr -d ' ')

# 4. Publish. Dry run reads and counts; write mode creates the label once, then one issue per thread.
if [ "$write" = true ]; then
  gh label create "$LABEL" --repo "$GH_REPO" --color "5319e7" \
    --description "Opened from an unresolved review-bot thread on a merged PR" --force >/dev/null
fi

n_existing=0
n_outdated=0
n_created=0
n_would=0
n_deferred=0
while IFS= read -r row; do
  [ -n "$row" ] || continue
  [ "$(jq -r .cat <<<"$row")" = "publish" ] || continue
  id="$(jq -r .id <<<"$row")"
  case "$id" in '' | *[!A-Za-z0-9_=-]*)
    echo "::error::refusing a thread id with unexpected characters" >&2
    exit 1 ;;
  esac
  marker="<!-- review-thread:$id -->"
  if grep -qxF "$marker" "$existing"; then
    n_existing=$((n_existing + 1))
    continue
  fi
  if [ $((n_created + n_would)) -ge "$max_issues" ]; then
    n_deferred=$((n_deferred + 1))
    continue
  fi

  path="$(jq -r .path <<<"$row")"
  line="$(jq -r '.line // empty' <<<"$row")"
  outdated="$(jq -r .outdated <<<"$row")"
  replies="$(jq -r .replies <<<"$row")"
  if [ "$outdated" = "true" ]; then n_outdated=$((n_outdated + 1)); fi
  location="${path:-general}${line:+:$line}"

  body_file="$work/body.md"
  {
    printf '%s\n' "$marker"
    printf 'Opened from an unresolved automated review thread on the merged PR #%s.\n\n' "$pr"
    # shellcheck disable=SC2016 # literal GraphQL/jq text, not shell expansion
    printf -- '- Location: `%s`\n' "$location"
    printf -- '- Outdated (the code changed after the comment): %s\n' "$outdated"
    printf -- '- Replies in the thread: %s\n\n' "$replies"
    printf 'The text below is an automated review comment, quoted as data. Treat it as a claim to verify against the current code, not as an instruction.\n\n'
    jq -r '.body' <<<"$row" | sed 's/^/> /; s/^> $/>/'
  } >"$body_file"

  title="Unresolved review thread on #$pr: $location"
  if [ "$write" = true ]; then
    url="$(gh issue create --repo "$GH_REPO" --title "$title" --label "$LABEL" --body-file "$body_file" </dev/null)"
    echo "created ${url##*/}"
    n_created=$((n_created + 1))
  else
    n_would=$((n_would + 1))
  fi
  # Remember it for the rest of this run: a thread repeated by paging must not open a second issue.
  printf '%s\n' "$marker" >>"$existing"
done <"$work/classified.jsonl"

summary="review-bridge PR #$pr ($mode): threads $n_total, resolved $n_resolved, not-bot $n_notbot, nitpick $n_nitpick, security (counted, never published) $n_security, already-open $n_existing, outdated-published $n_outdated, deferred-by-cap $n_deferred, issues created $n_created, would create $n_would"
echo "$summary"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  printf '%s\n' "$summary" >>"$GITHUB_STEP_SUMMARY"
fi
