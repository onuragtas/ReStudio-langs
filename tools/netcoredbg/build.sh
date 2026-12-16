#!/usr/bin/env bash
# Builds netcoredbg with the patches of this directory, and packs it in the layout of the Samsung archive.
#
# Only the program `netcoredbg` is new. The managed libraries and dbgshim come from the Samsung archive, which the script
# checks first. netcoredbg has the MIT license, and the archive contains its text.
#
# Usage: build.sh <output directory>. It needs git, curl, clang, cmake and ninja.
# A new archive needs a new REVISION here and in DotnetTools.kt, and a release with the tag netcoredbg-<version>.
set -euo pipefail

VERSION=3.2.0-1092
REVISION=restudio.3
RUNTIME_BRANCH=release/10.0

here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$1"
output=$(cd "$1" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) suffix=osx-arm64.zip checksum=f4fa33b3ff874910cc184b4bb3b9c56d0abdf5c6521cee0b144d7c6e4a6e59ea ;;
  Linux-aarch64) suffix=linux-arm64.tar.gz checksum=065ff49badec8a695dbea2de6ab6a330c774a191e426a217ab8cc05250627ccb ;;
  Linux-x86_64) suffix=linux-amd64.tar.gz checksum=080eb3b2d2152465f599d3b33d1ee6e747794e11cc0a3773ec689f5e5f2c5afa ;;
  *) echo "No netcoredbg for this platform" >&2; exit 1 ;;
esac

cd "$work"
curl -fsSL --retry 5 -o samsung "https://github.com/Samsung/netcoredbg/releases/download/$VERSION/netcoredbg-$suffix"
echo "$checksum  samsung" | shasum -a 256 -c -
mkdir package
case $suffix in
  *.zip) unzip -q samsung -d package ;;
  *) tar -xzf samsung -C package ;;
esac

git clone -q --depth 1 --branch "$VERSION" https://github.com/Samsung/netcoredbg.git source
for patch in "$here"/*.patch; do git -C source apply "$patch"; done
git clone -q --depth 1 --filter=blob:none --sparse --branch "$RUNTIME_BRANCH" https://github.com/dotnet/runtime.git runtime
git -C runtime sparse-checkout set eng src/native src/coreclr

CC=clang CXX=clang++ cmake -G Ninja -S source -B build -DCMAKE_BUILD_TYPE=Release -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
  -DCORECLR_DIR="$work/runtime/src/coreclr" -DBUILD_MANAGED=OFF
ninja -C build

cp build/src/netcoredbg package/netcoredbg/netcoredbg
cp source/LICENSE package/netcoredbg/LICENSE
strip -x package/netcoredbg/netcoredbg
if [ "$(uname -s)" = Darwin ]; then codesign --force --sign - package/netcoredbg/netcoredbg; fi
package/netcoredbg/netcoredbg --version

name="netcoredbg-$VERSION-$REVISION-$suffix"
case $suffix in
  *.zip) (cd package && zip -qr "$output/$name" netcoredbg) ;;
  *) tar -czf "$output/$name" -C package netcoredbg ;;
esac
shasum -a 256 "$output/$name"
