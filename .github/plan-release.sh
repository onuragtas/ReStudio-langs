#!/usr/bin/env bash
# Decides if this commit of main needs a release of the plugins, finds the version and creates the tag.
#
# The version is the highest published version of ReStudio-langs and ReStudio plus one, because the IDE and the plugins
# use the same numbers. The tag comes before the tests: GitHub refuses a tag of the workflow token on a commit whose
# workflow files are different from main, and main can change during the tests. A tag without a release comes from a run
# that failed, and the script moves it.
#
# Output on stdout: "tag=v<version>", or nothing without a release. The rest goes to stderr.
#
# Usage: .github/plan-release.sh [--dry-run]   (a dry run creates no tag)
# Environment: GH_TOKEN. GITHUB_REPOSITORY is onuragtas/ReStudio-langs by default.
set -euo pipefail

repository="${GITHUB_REPOSITORY:-onuragtas/ReStudio-langs}"
cd "$(dirname "$0")/.."

# A change in these files does not change the plugins.
not_in_plugins=(':(exclude)docs' ':(exclude).github' ':(exclude)tools' ':(exclude)testdata' ':(exclude)ui-tests'
  ':(exclude,glob)**/*.md' ':(exclude,glob)*/src/test/**' ':(exclude,glob)*/src/uiTest/**' ':(exclude,glob)**/.gitignore')

log() { echo "$*" >&2; }

# The versions of the published releases. A draft does not count.
versions() {
  gh api --paginate "repos/$1/releases?per_page=100" --jq '.[] | select(.draft | not) | .tag_name' \
    | sed -nE "s#^$2v([0-9]+\.[0-9]+\.[0-9]+)\$#\1#p" | sort -V
}

plugins="$(versions "$repository" '' | tail -n 1)"
ide="$(versions onuragtas/ReStudio restudio/ | tail -n 1)"
[ -n "$ide" ] && [ -n "$plugins" ] || { log "The script found no published version."; exit 1; }
log "Published: plugins $plugins, IDE $ide"

git fetch --quiet --depth 1 origin "refs/tags/v$plugins"
changed="$(git diff --name-only --no-renames FETCH_HEAD HEAD -- . "${not_in_plugins[@]}")"
if [ -z "$changed" ]; then
  log "The plugins have no change after $plugins. There is no release."
  exit 0
fi
log "Changed files after $plugins: $(wc -l <<< "$changed")"
sed -n 1,20p <<< "$changed" >&2

highest="$(printf '%s\n' "$ide" "$plugins" | sort -V | tail -n 1)"
tag="v${highest%.*}.$((${highest##*.} + 1))"
sha="$(git rev-parse HEAD)"
log "The next version: $tag at $sha"
if [ "${1:-}" != --dry-run ]; then
  if gh api "repos/$repository/git/ref/tags/$tag" > /dev/null 2>&1; then
    log "The tag $tag has no release. The script moves it."
    gh api --method PATCH "repos/$repository/git/refs/tags/$tag" -f sha="$sha" -F force=true > /dev/null
  else
    gh api "repos/$repository/git/refs" -f ref="refs/tags/$tag" -f sha="$sha" > /dev/null
  fi
fi
echo "tag=$tag"
