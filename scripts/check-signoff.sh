#!/usr/bin/env bash
set -euo pipefail
commits=$(git rev-list "$1..$2") || { echo "Cannot enumerate pull request commits." >&2; exit 1; }
if [[ -z "$commits" && "$3" -gt 0 ]]; then
    echo "Expected commits in the pull request range." >&2
    exit 1
fi
missing=0
for commit in $commits; do
    message=$(git log -1 --format=%B "$commit") || exit 1
    if ! grep -qiE '^Signed-off-by: .+ <.+@.+>' <<< "$message"; then
        echo "::error::$commit has no Signed-off-by line."
        missing=1
    fi
done
if [[ "$missing" -ne 0 ]]; then
    echo "See CONTRIBUTING.md#sign-your-work."
    exit 1
fi
echo "All commits are signed off."
