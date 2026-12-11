#!/usr/bin/env bash
set -euo pipefail
git fetch --no-tags origin refs/heads/main || { echo "Cannot fetch the release target origin/main." >&2; exit 1; }
if ! git merge-base --is-ancestor FETCH_HEAD "$1"; then
    echo "The release commit must contain the fetched origin/main before publishing." >&2
    exit 1
fi
