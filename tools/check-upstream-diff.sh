#!/usr/bin/env bash
# Patch-budget guard: every upstream file this fork MODIFIES must be listed in tools/upstream-allowlist.txt.
# New files are always allowed (they never conflict on upstream merges).
#   tools/check-upstream-diff.sh [base-ref]   (default: upstream/main)
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
base="${1:-upstream/main}"
allow="tools/upstream-allowlist.txt"
mb="$(git merge-base "$base" HEAD)"

# Modified (M), renamed (R) or deleted (D) upstream files, committed or not.
changed="$( { git diff --name-status "$mb"; git diff --name-status --cached "$mb"; } | awk '$1 ~ /^(M|D|R)/ {print $NF}' | sort -u)"

patterns="$(grep -vE '^\s*(#|$)' "$allow")"
violations=()
while IFS= read -r f; do
  [ -z "$f" ] && continue
  ok=0
  while IFS= read -r p; do
    # shellcheck disable=SC2053
    [[ "$f" == $p ]] && { ok=1; break; }
  done <<< "$patterns"
  [ "$ok" -eq 0 ] && violations+=("$f")
done <<< "$changed"

count="$(printf '%s\n' "$changed" | grep -c . || true)"
if [ "${#violations[@]}" -gt 0 ]; then
  echo "Upstream files modified outside the patch budget ($allow):"
  printf '  %s\n' "${violations[@]}"
  exit 1
fi
echo "patch budget OK: $count upstream file(s) modified, all allow-listed"
