#!/usr/bin/env bash
# Fetches the real projects of the quality cases at pinned commits into testdata/real/.
# Git ignores testdata/real/. Run it again to reset a project to its pinned commit.
# The .NET project treats NuGet audit warnings as errors. The restore and the cases turn the audit off (NuGetAudit=false).
#
# Usage: tools/quality/fetch.sh [name...]   (default: all projects)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
real="$here/../../testdata/real"
mkdir -p "$real"
export PATH=/opt/homebrew/bin:$HOME/go/bin:$HOME/.dotnet/tools:$PATH
export DOTNET_CLI_TELEMETRY_OPTOUT=1 COMPOSER_NO_INTERACTION=1

# name | repository | commit | setup command (runs in the project folder)
projects=(
  "go-fzf|https://github.com/junegunn/fzf|75bf7e10a37a1083bad048e520b61214652773a8|go mod download"
  "dotnet-cleanarch|https://github.com/jasontaylordev/CleanArchitecture|daf46a6d250f85cf27e0489229f05cd3ccdde891|dotnet restore CleanArchitecture.slnx -p:NuGetAudit=false -v q"
  "php-laravelio|https://github.com/laravelio/laravel.io|bc2bc721ae8ccc25d6b3b4e11cf2ae863628b32b|composer install --no-scripts --no-progress --ignore-platform-reqs"
  "web-bulletproof|https://github.com/alan2207/bulletproof-react|9506629ed003a561c6627735480cce4994244bb4|cd apps/react-vite && npx --yes yarn@1.22.22 install --frozen-lockfile --ignore-scripts --silent"
)

want=("$@")
for p in "${projects[@]}"; do
  IFS='|' read -r name repo commit setup <<<"$p"
  if [ ${#want[@]} -gt 0 ] && [[ ! " ${want[*]} " == *" $name "* ]]; then continue; fi
  dir="$real/$name"
  echo "== $name @ ${commit:0:10}"
  if [ ! -d "$dir/.git" ]; then git init -q "$dir"; git -C "$dir" remote add origin "$repo"; fi
  if ! git -C "$dir" cat-file -e "$commit^{commit}" 2>/dev/null; then
    git -C "$dir" fetch -q --depth 1 origin "$commit"
  fi
  git -C "$dir" checkout -q --force "$commit"
  git -C "$dir" clean -q -fd -e node_modules -e vendor -e artifacts -e obj -e bin
  (cd "$dir" && eval "$setup")
done
echo "ALL DONE"
