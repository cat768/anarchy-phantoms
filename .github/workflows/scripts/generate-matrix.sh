#!/usr/bin/env bash
# Emits the smoke-test matrix for GitHub Actions' `strategy.matrix`:
#   {"include":[{"server_type":"paper","mc_version":"1.21.9","channel":"ALPHA"}, ...]}
# One entry per (server_type, mc_version). Each leg boots that server twice
# (without and with Plan Player Analytics - see smoke-test.sh), so the
# with/without-Plan split is not a matrix axis: that would download and
# patch the same server jar twice on two separate runners.
#
# Versions come from PaperMC's Fill API: every Paper and Folia version
# >= MIN_VERSION that has at least one STABLE build, plus the pins below.
#
# PINNED_PAPER_VERSIONS: Paper 1.21.9 is this plugin's production target,
# but per Fill it only ever had ALPHA builds (superseded by 1.21.10 in the
# same cycle, unsupported since 07/10/2025), so STABLE-only discovery can
# never find it. A pin adds the version unconditionally with an explicit
# channel. If a pinned version later gets a STABLE build, discovery wins.
# Format: space-separated "mc_version:channel" pairs.
PINNED_PAPER_VERSIONS="1.21.9:ALPHA"
#
# Usage: MIN_VERSION=1.21.9 ./generate-matrix.sh
set -euo pipefail

MIN_VERSION="${MIN_VERSION:-1.21.9}"
UA="${UA:-anarchy-phantoms-ci/1.0}"
FILL_BASE="https://fill.papermc.io/v3/projects"

fill() {
  curl -sSf --retry 3 --retry-delay 3 --retry-all-errors -H "User-Agent: $UA" "$FILL_BASE/$1"
}

# "A >= B" for dotted versions; sort -V orders 1.9 < 1.10 < 26.1 correctly.
version_ge() {
  [ "$(printf '%s\n%s\n' "$1" "$2" | sort -V | tail -n1)" = "$1" ]
}

# Prints "mc_version:STABLE" for every version of $1 (paper|folia) that is
# >= MIN_VERSION and has a STABLE build. The versions endpoint doesn't carry
# channel info, so each candidate's builds are checked individually.
stable_versions() {
  local project="$1" versions v
  versions=$(fill "$project" | jq -r '.versions[][]' | sort -V -r) || {
    echo "::error::Could not fetch the version list for '$project' from Fill" >&2
    return 1
  }
  for v in $versions; do
    case "$v" in *-*) continue ;; esac # skip pre-releases / RCs
    version_ge "$v" "$MIN_VERSION" || continue
    if [ "$(fill "$project/versions/$v/builds" | jq 'any(.[]; .channel == "STABLE")' 2>/dev/null)" = "true" ]; then
      echo "$v:STABLE"
    fi
  done
}

PAPER=$(stable_versions paper)
# Merge pins; per version, a STABLE entry beats a pinned non-STABLE one.
PAPER=$(printf '%s\n%s\n' "$PAPER" "$PINNED_PAPER_VERSIONS" | tr ' ' '\n' | sed '/^$/d' \
  | awk -F: '!($1 in c) || $2 == "STABLE" { c[$1] = $2 } END { for (v in c) print v ":" c[v] }' \
  | sort -t: -k1,1 -V -r)
FOLIA=$(stable_versions folia || true)

echo "Paper: $(echo $PAPER)" >&2
echo "Folia: $(echo ${FOLIA:-<none>})" >&2

if [ -z "$PAPER" ]; then
  echo "::error::No Paper versions found >= $MIN_VERSION - refusing to emit an empty matrix" >&2
  exit 1
fi

{
  printf '%s\n' "$PAPER" | sed 's/^/paper:/'
  if [ -n "$FOLIA" ]; then printf '%s\n' "$FOLIA" | sed 's/^/folia:/'; fi
} | jq -R -s -c '
  split("\n") | map(select(length > 0) | split(":")
    | {server_type: .[0], mc_version: .[1], channel: .[2]})
  | {include: .}'
