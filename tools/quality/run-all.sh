#!/usr/bin/env bash
# Runs the quality suites (default: all) and prints the Markdown report.
# Needs the projects (tools/quality/fetch.sh) and the language servers on the PATH:
# gopls, roslyn-language-server, php + the Phpactor PHAR, vtsls.
# Results: .quality/<suite>.json, traffic: .quality/<suite>.trace.jsonl.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="${QUALITY_OUT:-$here/../../.quality}"
export PATH=/opt/homebrew/bin:$HOME/go/bin:$HOME/.dotnet/tools:$PATH
export DOTNET_CLI_TELEMETRY_OPTOUT=1
[ -d /opt/homebrew/opt/dotnet/libexec ] && export DOTNET_ROOT=/opt/homebrew/opt/dotnet/libexec
if [ $# -gt 0 ]; then suites=("$@"); else suites=(go dotnet php web); fi
for s in "${suites[@]}"; do
  echo "== $s" >&2
  node "$here/run.mjs" "$here/suites/$s.json" "$out" >&2
done
node "$here/report.mjs" "$out" "${suites[@]}"
