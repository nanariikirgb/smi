#!/usr/bin/env bash
# Vercel expects exactly 0 (skip) or 1 (build).
if [[ -n "${VERCEL_GIT_COMMIT_REF:-}" && "$VERCEL_GIT_COMMIT_REF" != main ]]; then
  exit 0
fi
prev="${VERCEL_GIT_PREVIOUS_SHA:-}"
current="$(git rev-parse HEAD 2>/dev/null)" || exit 1
[[ "$prev" =~ ^[a-f0-9]{40}$ && "$prev" != "$current" ]] || exit 1
if ! git cat-file -e "$prev^{commit}" 2>/dev/null; then
  git fetch --no-tags --depth=1 origin "$prev" >/dev/null 2>&1 || exit 1
fi
if git diff --quiet "$prev" "$current" -- . \
  ':(exclude)data/community-items.json' ':(exclude)mods/**' \
  ':(exclude)tests/**' ':(exclude).github/**' ':(exclude)README.md' \
  ':(exclude)cloudflare/**' ':(exclude)scripts/**'; then
  exit 0
fi
exit 1
