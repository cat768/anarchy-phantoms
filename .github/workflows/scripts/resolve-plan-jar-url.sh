#!/usr/bin/env bash
# Prints the download URL of the Bukkit-side jar on Plan Player Analytics'
# latest GitHub release.
#
# Resolved through the Releases API rather than a fixed
# ".../releases/latest/download/Plan.jar" URL: Plan's asset name is not
# stable (many releases ship versioned names like "Plan-5.9-build-3904.jar"),
# and the fixed URL 404s whenever it isn't literally "Plan.jar".
#
# CI calls this ONCE per run (generate-matrix job) and hands the URL to every
# smoke-test leg, so all legs test the same Plan build and the API is hit
# once instead of once per leg. smoke-test.sh also falls back to it for
# local runs where PLAN_JAR_URL isn't set.
#
# Optional env: GH_TOKEN (authenticates the call; unauthenticated requests
#               share a 60/hour limit per runner IP), UA (User-Agent).
set -euo pipefail

UA="${UA:-anarchy-phantoms-ci/1.0}"
auth=()
if [ -n "${GH_TOKEN:-}" ]; then auth=(-H "Authorization: Bearer $GH_TOKEN"); fi

# -sS still prints curl's reason (e.g. "returned error: 403") on failure.
release=$(curl -sSf --retry 3 --retry-delay 5 --retry-all-errors \
  -H "User-Agent: $UA" -H "Accept: application/vnd.github+json" "${auth[@]}" \
  "https://api.github.com/repos/plan-player-analytics/Plan/releases/latest") || {
  echo "::error::Could not query the GitHub API for Plan's latest release." >&2
  exit 1
}

# Prefer an exact "Plan.jar"; otherwise the first "Plan-*.jar" that isn't a
# Fabric/Bungee/Velocity build.
url=$(jq -r '
  [.assets[] | select(.name | test("^Plan\\.jar$"; "i"))] as $exact
  | [.assets[] | select(.name | test("^Plan[-_.].*\\.jar$"; "i"))
               | select(.name | test("fabric|bungee|velocity"; "i") | not)] as $versioned
  | ($exact + $versioned)[0].browser_download_url // empty
' <<<"$release")

if [ -z "$url" ]; then
  echo "::error::No Plan.jar-like asset on Plan's latest GitHub release." >&2
  exit 1
fi
echo "$url"
