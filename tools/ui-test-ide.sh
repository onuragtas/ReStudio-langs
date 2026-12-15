#!/bin/bash
# Makes the IDE for the UI tests of the languages (ui-tests/) in ~/.restudio-dev/ui-test-ide. Argument: the macOS archive (.sit) of a
# local ReStudio build without a signature. In the fork repository, this makes the archive:
#   ./installers.cmd -Dintellij.build.target.os=mac -Dintellij.build.skip.build.steps=windows_artifacts,mac_dmg,mac_sign,mac_notarize
set -euo pipefail
archive=${1:?Give the .sit archive of a local build}
target="$HOME/.restudio-dev/ui-test-ide"
rm -rf "${target:?}"
mkdir -p "$target"
ditto -x -k "$archive" "$target"
plugins=("$target"/*.app/Contents/restudio-plugins)
# IDE Starter installs these plugins from this repository. The plugins of other projects stay: LSP4IJ, Dart and Flutter.
for name in core go dotnet web php spring data gitflow; do rm -rf "${plugins[0]:?}/$name"; done
ls "${plugins[0]}"
